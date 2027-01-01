"""The reported metrics, on rankings small enough to work out by hand."""

import pytest

from fraud import evaluate


def test_recall_at_a_review_rate():
    # 10 payments, 2 frauds: one ranked first, one ranked fourth.
    scores = [0.9, 0.8, 0.7, 0.6, 0.5, 0.4, 0.3, 0.2, 0.1, 0.0]
    fraud = [True, False, False, True] + [False] * 6

    assert evaluate.recall_at(0.1, fraud, scores) == 0.5
    assert evaluate.recall_at(0.3, fraud, scores) == 0.5
    assert evaluate.recall_at(0.4, fraud, scores) == 1.0


def test_tied_scores_over_the_review_rate_are_not_reviewed():
    # One threshold can't split a tie, so reviewing any of the three would break the rate.
    assert evaluate.recall_at(0.5, [True, True, False, False], [0.9, 0.5, 0.5, 0.5]) == 0.5
    assert evaluate.recall_at(0.5, [True, True, False, False], [0.5, 0.5, 0.5, 0.1]) == 0.0


def test_precision_recall_auc():
    # Precision 1 at the first fraud and 2/4 at the second: (1 + 0.5) / 2.
    fraud = [True, False, False, True]
    metrics = evaluate.metrics(fraud, [0.9, 0.8, 0.7, 0.6])

    assert metrics["pr_auc"] == pytest.approx(0.75)
    assert set(metrics) == {
        "pr_auc",
        "fraud_rate",
        "recall_at_0.5pct",
        "recall_at_1pct",
        "recall_at_2pct",
    }
    assert metrics["fraud_rate"] == 0.5
