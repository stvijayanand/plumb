"""The rule loop as a table: rules are pure functions of the snapshot, so this is
their interface. Fake rule lists stand in for the multi-rule cases."""

import pytest

from risk import challenger, models, rule_sets, rules
from risk.rules import FIRED, NOT_EVALUATED, NOT_FIRED, RuleResult


def fires(action: str, code: str):
    return lambda snapshot: RuleResult(code.lower(), FIRED, action=action, reason_code=code)


def quiet(snapshot):
    return RuleResult("quiet", NOT_FIRED)


def blind(snapshot):
    return RuleResult("blind", NOT_EVALUATED)


@pytest.mark.parametrize(
    ("rule_set", "decision", "codes"),
    [
        ([quiet, blind], "approve", []),
        ([fires("step_up", "A")], "step_up", ["A"]),
        ([fires("step_up", "A"), fires("review", "B")], "review", ["A", "B"]),
        ([fires("review", "B"), fires("step_up", "A")], "review", ["B", "A"]),
        (
            [fires("step_up", "A"), fires("decline", "C"), fires("review", "B")],
            "decline",
            ["A", "C", "B"],
        ),
        ([fires("review", "B"), quiet, blind], "review", ["B"]),
    ],
)
def test_the_most_restrictive_action_fired_wins_whatever_the_rule_order(rule_set, decision, codes):
    result = rules.evaluate(rule_set, {"request": {}})

    assert result.decision == decision
    assert result.reason_codes == codes
    assert len(result.results) == len(rule_set)


def velocity(**counts) -> dict:
    features = {"window_seconds": 600, "method_attempts": 1, "payer_attempts": None}
    features |= {"payer_distinct_methods": None} | counts
    return {"request": {"method": "ach"}, "velocity": features}


@pytest.mark.parametrize(
    ("counts", "decision", "codes"),
    [
        ({}, "approve", []),
        ({"payer_attempts": 3, "method_attempts": 3}, "approve", []),
        ({"payer_attempts": 4}, "step_up", ["VELOCITY_ELEVATED"]),
        ({"method_attempts": 4}, "step_up", ["VELOCITY_ELEVATED"]),
        ({"payer_attempts": 9, "payer_distinct_methods": 4}, "step_up", ["VELOCITY_ELEVATED"]),
        ({"payer_attempts": 10}, "decline", ["VELOCITY_EXTREME", "VELOCITY_ELEVATED"]),
        ({"method_attempts": 10}, "decline", ["VELOCITY_EXTREME", "VELOCITY_ELEVATED"]),
        ({"payer_attempts": 3, "payer_distinct_methods": 5}, "decline", ["VELOCITY_EXTREME"]),
        # no payer reference: the payer rules are not evaluated, the method rules still are
        ({"method_attempts": 9}, "step_up", ["VELOCITY_ELEVATED"]),
    ],
)
def test_velocity_rules_read_only_the_snapshot_counts(counts, decision, codes):
    result = rule_sets.evaluate("rules-v2", velocity(**counts))

    assert result.decision == decision
    assert result.reason_codes == codes


def history_snapshot(amount_cents: int, *, paid_before=False, amounts=(), request=None) -> dict:
    """A snapshot with the payer's history; `paid_before` and `amounts` are None
    when the payer or the payment method is unknown to the call."""
    return {
        "request": {"method": "card", "amount_cents": amount_cents} | (request or {}),
        "velocity": velocity()["velocity"],
        "history": {
            "payment_method_paid_before": paid_before,
            "payer_amounts_cents": None if amounts is None else list(amounts),
        },
    }


@pytest.mark.parametrize(
    ("amount_cents", "paid_before", "decision", "codes"),
    [
        (100_000, False, "step_up", ["NEW_PAYMENT_METHOD_LARGE_AMOUNT"]),
        (250_000, False, "step_up", ["NEW_PAYMENT_METHOD_LARGE_AMOUNT"]),
        (99_999, False, "approve", []),  # below $1,000
        (100_000, True, "approve", []),  # a familiar payment method
        (100_000, None, "approve", []),  # no payer reference, or no fingerprint: not evaluated
    ],
)
def test_new_payment_method_with_a_large_amount_steps_up(
    amount_cents, paid_before, decision, codes
):
    snapshot = history_snapshot(amount_cents, paid_before=paid_before, amounts=None)

    result = rule_sets.evaluate("rules-v3", snapshot)

    assert (result.decision, result.reason_codes) == (decision, codes)
    rule = next(r for r in result.results if r.rule == "new_payment_method_large_amount")
    assert (rule.status == NOT_EVALUATED) == (paid_before is None)


@pytest.mark.parametrize(
    ("amount_cents", "amounts", "decision", "codes"),
    [
        (50_001, [10_000, 10_000, 10_000], "review", ["AMOUNT_ANOMALY"]),
        (50_000, [10_000, 10_000, 10_000], "approve", []),  # not above 5 x the median
        (50_001, [10_000, 10_000], "approve", []),  # fewer than 3 payments: not evaluated
        (50_001, None, "approve", []),  # no payer reference: not evaluated
        # the median, not the mean: one large payment does not hide an anomaly
        (50_001, [10_000, 10_000, 10_000, 900_000], "review", ["AMOUNT_ANOMALY"]),
        # an even sample's median is the middle pair's mean: (10_000 + 30_000) / 2 = 20_000
        (100_001, [10_000, 10_000, 30_000, 900_000], "review", ["AMOUNT_ANOMALY"]),
        (100_000, [10_000, 10_000, 30_000, 900_000], "approve", []),
    ],
)
def test_an_amount_over_five_times_the_payers_median_goes_to_review(
    amount_cents, amounts, decision, codes
):
    snapshot = history_snapshot(amount_cents, paid_before=None, amounts=amounts)

    result = rule_sets.evaluate("rules-v3", snapshot)

    assert (result.decision, result.reason_codes) == (decision, codes)
    rule = next(r for r in result.results if r.rule == "amount_anomaly")
    assert (rule.status == NOT_EVALUATED) == (amounts is None or len(amounts) < 3)


def test_review_outranks_step_up_when_both_new_rules_fire():
    snapshot = history_snapshot(600_000, paid_before=False, amounts=[10_000] * 3)

    result = rule_sets.evaluate("rules-v3", snapshot)

    assert result.decision == "review"
    assert result.reason_codes == ["NEW_PAYMENT_METHOD_LARGE_AMOUNT", "AMOUNT_ANOMALY"]


@pytest.mark.parametrize(
    ("amount_cents", "v3", "v4"),
    [
        (5_000, "approve", "approve"),  # 5 times the median
        (6_000, "review", "approve"),
        (10_000, "review", "approve"),  # 10 times
        (10_001, "review", "review"),
    ],
)
def test_rules_v4_reviews_an_amount_over_ten_times_the_median(amount_cents, v3, v4):
    snapshot = {
        "request": {"method": "ach", "amount_cents": amount_cents},
        "velocity": velocity()["velocity"],
        "history": {"payment_method_paid_before": True, "payer_amounts_cents": [1_000] * 3},
    }

    assert rule_sets.evaluate("rules-v3", snapshot).decision == v3
    assert rule_sets.evaluate("rules-v4", snapshot).decision == v4


@pytest.mark.parametrize(
    ("score", "decision", "codes"),
    [
        (0.0039, "approve", []),
        (0.004, "step_up", ["MODEL_SCORE_STEP_UP"]),
        (0.1, "review", ["MODEL_SCORE_REVIEW"]),
        (0.97, "decline", ["MODEL_SCORE_DECLINE"]),
    ],
)
def test_rules_v4_score_thresholds(score, decision, codes):
    class Scores:
        def score(self, snapshot):
            return models.Score("made-up", score, ())

    snapshot = {
        "request": {"method": "ach", "amount_cents": 1_000},
        "velocity": velocity()["velocity"],
        "history": {"payment_method_paid_before": True, "payer_amounts_cents": []},
    }

    outcome = challenger.decide("rules-v4", Scores(), snapshot)

    assert (outcome.decision, outcome.reason_codes) == (decision, codes)
