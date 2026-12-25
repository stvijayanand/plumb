"""The rule loop as a table: rules are pure functions of the snapshot, so this is
their interface. Fake rule sets are registered for the multi-rule cases."""

import pytest

from risk import rules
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
def test_the_most_restrictive_action_fired_wins_whatever_the_rule_order(
    monkeypatch, rule_set, decision, codes
):
    monkeypatch.setitem(rules.RULE_SETS, "test", rule_set)

    result = rules.evaluate("test", {"request": {}})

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
    result = rules.evaluate("rules-v1", velocity(**counts))

    assert result.decision == decision
    assert result.reason_codes == codes
