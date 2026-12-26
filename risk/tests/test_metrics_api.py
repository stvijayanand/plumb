"""The risk service's metrics at GET /metrics: make decisions, then read them."""

from prometheus_client.parser import text_string_to_metric_families

from tests.conftest import attempt

CARD_GEO_MISMATCH = {"payer": {"country": "US"}, "payment_method": {"country": "BR"}}


def scrape(risk) -> dict[tuple[str, tuple], float]:
    """Every sample on /metrics, by (name, sorted labels)."""
    response = risk.client.get("/metrics")
    assert response.status_code == 200
    return {
        (s.name, tuple(sorted(s.labels.items()))): s.value
        for family in text_string_to_metric_families(response.text)
        for s in family.samples
    }


def test_decisions_are_counted_by_outcome(risk):
    risk.decide(attempt())
    risk.decide(attempt())
    risk.decide(attempt(**CARD_GEO_MISMATCH))

    samples = scrape(risk)

    assert samples[("risk_decisions_total", (("decision", "approve"),))] == 2
    assert samples[("risk_decisions_total", (("decision", "step_up"),))] == 1


def test_a_replayed_attempt_is_not_a_new_decision(risk):
    body = attempt()
    risk.decide(body)
    risk.decide(body)

    assert scrape(risk)[("risk_decisions_total", (("decision", "approve"),))] == 1


def test_rules_fired_are_counted_by_reason_code(risk):
    risk.decide(attempt(**CARD_GEO_MISMATCH))
    risk.decide(attempt(**CARD_GEO_MISMATCH))
    risk.decide(attempt())

    samples = scrape(risk)

    assert samples[("risk_rules_fired_total", (("reason_code", "GEO_MISMATCH"),))] == 2


def test_decision_latency_is_a_histogram_of_decisions_served(risk):
    risk.decide(attempt())
    body = attempt()
    risk.decide(body)
    risk.decide(body)  # a replay is served too
    risk.decide(attempt(amount_cents=0), validate_request=False)  # a 422 is no decision

    samples = scrape(risk)

    assert samples[("risk_decision_duration_seconds_count", ())] == 3
    assert samples[("risk_decision_duration_seconds_bucket", (("le", "+Inf"),))] == 3
    assert ("risk_decision_duration_seconds_bucket", (("le", "0.05"),)) in samples
    assert samples[("risk_decision_duration_seconds_sum", ())] > 0


def test_two_services_in_one_process_keep_separate_metrics(risk, settings):
    from fastapi.testclient import TestClient

    from risk.app import create_app
    from tests.conftest import Risk

    risk.decide(attempt())
    with TestClient(create_app(settings)) as other:
        assert ("risk_decisions_total", (("decision", "approve"),)) not in scrape(Risk(other))
