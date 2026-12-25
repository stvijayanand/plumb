"""The risk service at its HTTP API, against a real Postgres."""

import uuid
from concurrent.futures import ThreadPoolExecutor

import pytest

from tests.conftest import attempt

CARD_GEO_MISMATCH = {"payer": {"country": "US"}, "payment_method": {"country": "BR"}}


def test_an_attempt_with_nothing_to_flag_is_approved(risk):
    body = attempt()
    reply = risk.decide(body)

    assert reply.status_code == 200
    assert reply.json()["attempt_id"] == body["attempt_id"]
    assert reply.json()["decision"] == "approve"
    assert reply.json()["rule_set"] == "rules-v1"
    assert reply.json()["reason_codes"] == []


def test_a_request_failing_the_schema_is_422(risk):
    for bad in (
        {"attempt_id": "not-a-uuid"},
        attempt(method="crypto"),
        attempt(amount_cents=0),
        attempt(payer={"country": "usa"}),
        attempt(payer={"ip": "not an ip"}),
        attempt(unknown_field=1),
    ):
        assert risk.decide(bad, validate_request=False).status_code == 422
    assert risk.client.post("/v1/decisions", content=b"{nope").status_code == 422


class TestGeography:
    def test_a_card_with_differing_countries_steps_up(self, risk):
        reply = risk.decide(attempt(**CARD_GEO_MISMATCH))

        assert reply.json()["decision"] == "step_up"
        assert reply.json()["reason_codes"] == ["GEO_MISMATCH"]

    def test_matching_countries_do_not_fire(self, risk):
        reply = risk.decide(attempt(payer={"country": "US"}, payment_method={"country": "US"}))

        assert reply.json()["decision"] == "approve"
        assert reply.json()["reason_codes"] == []

    @pytest.mark.parametrize(
        "extra",
        [
            {"payer": {"country": "US"}},
            {"payment_method": {"country": "BR"}},
            {"payer": {"reference": "p-1"}, "payment_method": {"fingerprint": "fp"}},
        ],
    )
    def test_not_evaluated_when_either_country_is_missing(self, risk, admin, extra):
        body = attempt(**extra)
        assert risk.decide(body).json()["decision"] == "approve"

        entry = risk.client.get(f"/v1/decisions/{body['attempt_id']}").json()
        [result] = entry["rule_results"]
        assert result["status"] == "not_evaluated"

    def test_never_evaluated_for_ach(self, risk):
        body = attempt(method="ach", **CARD_GEO_MISMATCH)
        assert risk.decide(body).json()["decision"] == "approve"

        entry = risk.client.get(f"/v1/decisions/{body['attempt_id']}").json()
        assert entry["rule_results"][0]["status"] == "not_evaluated"


class TestDecisionLog:
    def test_the_log_row_and_outbox_row_exist_before_the_reply(self, risk, admin):
        body = attempt(**CARD_GEO_MISMATCH)
        reply = risk.decide(body)
        assert reply.status_code == 200

        rows = admin.execute(
            "SELECT decision, reason_codes, rule_set FROM decision WHERE attempt_id = %s",
            (body["attempt_id"],),
        ).fetchall()
        assert rows == [("step_up", ["GEO_MISMATCH"], "rules-v1")]

        outbox = admin.execute(
            "SELECT topic, aggregate_id, aggregate_version, payload->>'decision' "
            "FROM outbox WHERE aggregate_id = %s",
            (body["payment_id"],),
        ).fetchall()
        assert outbox == [("risk.decisions", body["payment_id"], 1, "step_up")]

    def test_get_returns_the_full_log_entry(self, risk):
        body = attempt(**CARD_GEO_MISMATCH)
        risk.decide(body)

        entry = risk.client.get(f"/v1/decisions/{body['attempt_id']}")

        assert entry.status_code == 200
        entry = entry.json()
        assert entry["attempt_id"] == body["attempt_id"]
        assert entry["payment_id"] == body["payment_id"]
        assert entry["merchant_id"] == "merchant-1"
        assert entry["decision"] == "step_up"
        assert entry["reason_codes"] == ["GEO_MISMATCH"]
        assert entry["rule_set"] == "rules-v1"
        assert entry["request"] == body
        assert entry["snapshot"]["request"] == body
        assert entry["rule_results"] == [
            {
                "rule": "geo_mismatch",
                "status": "fired",
                "action": "step_up",
                "reason_code": "GEO_MISMATCH",
            }
        ]
        assert entry["decided_at"]
        assert entry["duration_ms"] >= 0

    def test_get_of_an_unknown_attempt_is_404(self, risk):
        assert risk.client.get(f"/v1/decisions/{uuid.uuid4()}").status_code == 404

    def test_a_second_ask_returns_the_logged_decision_even_with_a_different_body(
        self, risk, admin, caplog
    ):
        body = attempt(**CARD_GEO_MISMATCH)
        first = risk.decide(body).json()

        different = {**body, "amount_cents": 1, "payer": {"country": "BR"}}
        with caplog.at_level("WARNING"):
            second = risk.decide(different).json()

        assert second == first
        assert any(body["attempt_id"] in r.getMessage() for r in caplog.records)
        [(count,)] = admin.execute(
            "SELECT count(*) FROM decision WHERE attempt_id = %s", (body["attempt_id"],)
        ).fetchall()
        assert count == 1

    def test_concurrent_calls_for_one_attempt_give_one_log_row(self, risk, admin):
        body = attempt(**CARD_GEO_MISMATCH)

        with ThreadPoolExecutor(max_workers=8) as pool:
            replies = list(pool.map(lambda _: risk.decide(body), range(16)))

        assert {r.status_code for r in replies} == {200}
        assert len({r.text for r in replies}) == 1
        [(rows,)] = admin.execute(
            "SELECT count(*) FROM decision WHERE attempt_id = %s", (body["attempt_id"],)
        ).fetchall()
        [(events,)] = admin.execute(
            "SELECT count(*) FROM outbox WHERE aggregate_id = %s", (body["payment_id"],)
        ).fetchall()
        assert (rows, events) == (1, 1)


class TestPostgresDown:
    def test_a_paused_postgres_is_503_and_not_ready(self, postgres, client, risk):
        assert client.get("/health").status_code == 200
        container = postgres.get_wrapped_container()
        container.pause()
        try:
            decide = risk.decide(attempt(), validate_request=False)
            health = client.get("/health")
        finally:
            container.unpause()

        assert decide.status_code == 503
        assert health.status_code == 503
        assert health.json()["status"] == "not_ready"
