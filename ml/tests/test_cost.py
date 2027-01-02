"""The cost of decisions and the choice of thresholds, on payments few enough to work out by
hand."""

import itertools
from dataclasses import replace

import numpy as np
import pytest

from fraud import cost

PARAMETERS = cost.load()


@pytest.mark.parametrize(
    ("decision", "fraud_cents", "genuine_cents"),
    [
        # A $100 payment. Missed fraud costs the amount and the $15 chargeback fee.
        ("approve", 11_500, 0),
        # A step-up stops 90% of fraud, and loses 5% of genuine payers their 10% margin.
        ("step_up", 1_150, 50),
        # Every review costs $4, and the analyst is right.
        ("review", 400, 400),
        # A false decline loses 10% of the amount.
        ("decline", 0, 1_000),
    ],
)
def test_what_a_decision_costs(decision, fraud_cents, genuine_cents):
    amounts, fraud = [10_000, 10_000], [True, False]
    decisions = cost.codes([decision, decision])

    assert list(cost.costs(PARAMETERS, decisions, amounts, fraud)) == pytest.approx(
        [fraud_cents, genuine_cents]
    )


def test_the_score_proposes_and_the_more_restrictive_of_it_and_the_rules_wins():
    thresholds = {"step_up": 0.2, "review": 0.5, "decline": 0.9}
    rules = cost.codes(["approve", "approve", "approve", "approve", "review", "step_up"])

    decided = cost.decide(rules, [0.1, 0.2, 0.5, 0.95, 0.3, 0.1], thresholds)

    assert [cost.ACTIONS[d] for d in decided] == [
        "approve",
        "step_up",  # a score on a threshold is in its band
        "review",
        "decline",
        "review",
        "step_up",
    ]


def test_an_action_without_a_threshold_is_never_proposed():
    decided = cost.decide(cost.codes(["approve"]), [1.0], {"review": 0.5})

    assert [cost.ACTIONS[d] for d in decided] == ["review"]


def made_payments(n=400, seed=7):
    rng = np.random.default_rng(seed)
    scores = rng.random(n) ** 3
    fraud = rng.random(n) < scores * 0.6
    amounts = rng.integers(100, 100_000, n)
    rules = rng.choice([0, 0, 0, 0, 0, 0, 0, 0, 1, 2], n).astype(np.int8)
    return rules, scores, amounts, fraud


GRID = [0.05, 0.1, 0.2, 0.4, 0.6, 0.8]


@pytest.mark.parametrize("cap", [1.0, 0.2, 0.12])
def test_the_chosen_thresholds_are_the_cheapest_within_the_review_cap(cap):
    rules, scores, amounts, fraud = made_payments()
    parameters = replace(PARAMETERS, review_rate_cap=cap)

    chosen = cost.choose(parameters, rules, scores, amounts, fraud, GRID)

    # Every other choice, one at a time.
    allowed = []
    for step_up, review, decline in itertools.product([*GRID, None], repeat=3):
        thresholds = {"step_up": step_up, "review": review, "decline": decline}
        thresholds = {a: t for a, t in thresholds.items() if t is not None}
        if list(thresholds.values()) != sorted(thresholds.values()):
            continue
        decided = cost.decide(rules, scores, thresholds)
        if np.mean(decided == cost.ACTIONS.index("review")) <= cap:
            allowed.append(cost.costs(parameters, decided, amounts, fraud).sum())
    decided = cost.decide(rules, scores, chosen)
    assert np.mean(decided == cost.ACTIONS.index("review")) <= cap
    assert cost.costs(parameters, decided, amounts, fraud).sum() == pytest.approx(min(allowed))


def test_of_thresholds_that_cost_the_same_the_highest_are_chosen():
    # Nothing scores between 0.1 and 0.8, so every threshold there does the same.
    rules = cost.codes(["approve", "approve"])

    chosen = cost.choose(PARAMETERS, rules, [0.05, 0.9], [500_000, 500_000], [False, True], GRID)

    assert chosen["decline"] == 0.8


def test_rules_that_review_more_than_the_cap_leave_nothing_to_choose():
    rules = cost.codes(["review", "approve"])

    with pytest.raises(cost.OverReviewCap, match="50.00%"):
        cost.choose(PARAMETERS, rules, [0.01, 0.9], [100, 100], [False, True], GRID)


def test_what_was_caught_and_what_was_wrongly_stopped_by_count_and_amount():
    decisions = cost.codes(["approve", "step_up", "decline", "review", "step_up", "approve"])
    amounts = [100, 200, 400, 800, 1_600, 3_200]
    fraud = [True, True, True, False, False, False]

    report = cost.report(PARAMETERS, decisions, amounts, fraud)

    # A step-up stops 90% of fraud and loses 5% of genuine payers; a review is right.
    assert report["fraud"] == {"count": 3, "cents": 700}
    assert report["fraud_caught"] == pytest.approx({"count": 1.9, "cents": 580})
    assert report["false_positives"] == pytest.approx({"count": 0.05, "cents": 80})
    assert report["genuine_not_approved"] == {"count": 2, "cents": 2_400}
    assert report["decisions"]["step_up"] == {
        "fraud": {"count": 1, "cents": 200},
        "genuine": {"count": 1, "cents": 1_600},
    }
    assert report["review_rate"] == pytest.approx(1 / 6)
    assert report["cost_cents"] == pytest.approx(
        cost.costs(PARAMETERS, decisions, amounts, fraud).sum()
    )
