"""The shadow-vs-live report (#177): what champion and challenger cost on mature labels, where
they disagree, and whether the challenger passes the go-live test. Costs are worked by hand
from cost-v1: missed fraud is the amount plus $15, a review $4, a false decline 10% of it."""

from datetime import UTC, datetime, timedelta

import pytest

from fraud import cost, shadow_report
from fraud.replay_harness import Decided

START = datetime(2020, 7, 1, tzinfo=UTC)


def payment(day, usd, champion, challenger, *, fraud=False, scoring_ms=1.0, n=0) -> Decided:
    return Decided(
        f"t-{day}-{n}",
        START + timedelta(days=day),
        usd * 100,
        champion,
        challenger,
        0.5,
        scoring_ms,
        fraud,
    )


def period(**changes) -> list[Decided]:
    """Day 100 is the end, so a label has matured for a payment of day 40 or earlier."""
    return [
        payment(0, 100, "approve", "decline", fraud=True, **changes),
        payment(1, 200, "review", "approve", **changes),
        payment(40, 50, "approve", "approve", **changes),
        payment(41, 1_000, "approve", "approve", fraud=True, **changes),
        payment(100, 70, "approve", "review", **changes),
    ]


def summarise(decided):
    return shadow_report.summarise(decided, cost.load())


def test_only_payments_whose_labels_have_matured_are_costed():
    results = summarise(period())

    assert results["payments"] == {"all": 5, "mature": 3, "mature_fraud": 1}
    assert results["cost"]["champion"]["cost_cents"] == 11_500 + 400
    assert results["cost"]["challenger"]["cost_cents"] == 0
    assert results["review_rate"]["champion"] == {"all": 0.2, "mature": pytest.approx(1 / 3)}
    assert results["review_rate"]["challenger"] == {"all": 0.2, "mature": 0}


def test_disagreements_are_counted_and_costed_by_what_each_decided():
    results = summarise(period())

    assert results["disagreements"] == [
        {
            "champion": "approve",
            "challenger": "review",
            "payments": 1,
            "mature": 0,
            "fraud": 0,
            "champion_cents": 0,
            "challenger_cents": 0,
        },
        {
            "champion": "approve",
            "challenger": "decline",
            "payments": 1,
            "mature": 1,
            "fraud": 1,
            "champion_cents": 11_500,
            "challenger_cents": 0,
        },
        {
            "champion": "review",
            "challenger": "approve",
            "payments": 1,
            "mature": 1,
            "fraud": 0,
            "champion_cents": 400,
            "challenger_cents": 0,
        },
    ]


def test_a_challenger_cheaper_within_the_review_cap_and_fast_enough_is_a_go():
    results = summarise(period())

    assert results["go_live"] == {"cheaper": True, "reviews": True, "latency": True, "go": True}


@pytest.mark.parametrize(
    "decided, failed",
    [
        pytest.param([payment(0, 50, "approve", "approve"), payment(70, 1, "approve", "approve")],
                     "cheaper", id="no cheaper"),
        pytest.param([payment(0, 100, "approve", "review", fraud=True),
                      payment(70, 1, "approve", "approve")], "reviews", id="reviews too many"),
        pytest.param(period(scoring_ms=20.0), "latency", id="p99 not under 20 ms"),
    ],
)  # fmt: skip
def test_failing_any_part_of_the_go_live_test_is_a_no_go(decided, failed):
    go_live = summarise(decided)["go_live"]

    assert go_live == {"cheaper": True, "reviews": True, "latency": True} | {
        failed: False,
        "go": False,
    }


def test_the_report_states_the_verdict_and_the_comparison(tmp_path):
    shadow_report.publish(summarise(period(scoring_ms=25.0)), tmp_path)

    page = (tmp_path / "shadow-vs-live-phase4.md").read_text(encoding="utf-8")
    assert "**No-go.**" in page
    assert "| Scoring p99 under 20 ms | 25.0 ms | no |" in page
    assert "$119" in page  # the champion's cost on mature labels


def test_a_period_with_no_mature_label_has_nothing_to_compare():
    with pytest.raises(ValueError, match="no payment"):
        summarise([payment(0, 50, "approve", "approve")])
