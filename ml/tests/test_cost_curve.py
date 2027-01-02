"""The published cost curve, on the committed sample: what it writes, and that it decides
payments as the shadow scorer would."""

import itertools
import json
from collections import Counter
from dataclasses import asdict, replace
from operator import attrgetter

import pytest
from risk import challenger, models, rule_sets

from fraud import cost, cost_curve, snapshots, sparkov, training_set


def _moved_into_the_evaluated_periods():
    """The committed sample's transactions, all of them from early 2019, moved in time so that
    the first half falls in the validation period and the second in the test period."""
    sample = sparkov.sample()
    halfway = sorted(t.at_ms for t in sample)[len(sample) // 2]
    offset = int(dict(training_set.SPLITS)["test"].timestamp() * 1000) - halfway
    return [replace(t, at_ms=t.at_ms + offset) for t in sample]


SAMPLE = _moved_into_the_evaluated_periods()
# The sample is three payers, whose rules review more than 2% of their payments.
UNCAPPED = replace(cost.load(), review_rate_cap=1.0)


@pytest.fixture(scope="module")
def published(tmp_path_factory):
    out = tmp_path_factory.mktemp("docs")
    cost_curve.publish(cost_curve.run(SAMPLE, UNCAPPED), out)
    return out


def results(published) -> dict:
    return json.loads((published / "cost-curve.json").read_text())


def test_the_chart_thresholds_parameters_and_sensitivity_are_published(published):
    page = (published / "cost-curve.md").read_text(encoding="utf-8")

    assert "![" in page and "(cost-curve.svg)" in page
    assert (published / "cost-curve.svg").read_text(encoding="utf-8").startswith("<?xml")
    assert results(published)["parameters"]["version"] == "cost-v1"
    for name in ("chargeback_fee_cents", "review_rate_cap", "step_up_fraud_stop_rate"):
        assert name in page
    assert "## Sensitivity" in page
    for action, threshold in results(published)["thresholds"].items():
        assert f"| {action} | {threshold:g} |" in page


def test_the_test_period_is_reported_for_the_rules_the_model_and_both(published):
    test_period = [t for t in SAMPLE if training_set.split_of(t.at_ms) == "test"]
    frauds = [t.amount_cents for t in test_period if t.is_fraud]

    reports = results(published)["test"]

    assert set(reports) == {"rules-v3", "rules-v4", "fraud-v1", "rules-v4+fraud-v1"}
    for report in reports.values():
        assert report["fraud"] == {"count": len(frauds), "cents": sum(frauds)}


def test_payments_are_decided_as_the_challenger_would(published):
    thresholds = results(published)["thresholds"]
    model = models.load("fraud-v1")
    expected = Counter()
    by_payer = itertools.groupby(SAMPLE, attrgetter("payer"))
    for _, transactions in by_payer:
        own = list(transactions)
        for t, snapshot in zip(own, snapshots.of_payer(own), strict=True):
            if training_set.split_of(t.at_ms) != "test":
                continue
            rules = challenger.decide("rules-v4", None, snapshot).decision
            band = cost.decide(cost.codes([rules]), [model.score(snapshot).score], thresholds)
            expected[cost.ACTIONS[band[0]]] += 1

    decisions = results(published)["test"]["rules-v4+fraud-v1"]["decisions"]

    assert {
        action: d["fraud"]["count"] + d["genuine"]["count"]
        for action, d in decisions.items()
        if d["fraud"]["count"] + d["genuine"]["count"]
    } == expected


def test_publishing_the_same_results_writes_the_same_files(published, tmp_path):
    cost_curve.publish(cost_curve.run(SAMPLE, UNCAPPED), tmp_path)

    for name in ("cost-curve.md", "cost-curve.svg", "cost-curve.json"):
        assert (tmp_path / name).read_bytes() == (published / name).read_bytes()


def test_the_challengers_rule_set_holds_the_published_thresholds():
    published_file = cost_curve.DOCS / "cost-curve.json"
    chosen = json.loads(published_file.read_text(encoding="utf-8"))

    rule_set = rule_sets.get(chosen["rules"])

    assert rule_set.config[challenger.SCORE_THRESHOLDS] == chosen["thresholds"]
    assert chosen["parameters"] == asdict(cost.load())
