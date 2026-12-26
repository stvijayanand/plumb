"""Velocity counting at the HTTP API, against real Postgres and Redis."""

from concurrent.futures import ThreadPoolExecutor

from testcontainers.community.redis import RedisContainer

from risk.app import create_app
from tests.conftest import Risk, attempt, redis_url


def payer(reference: str) -> dict:
    return {"reference": reference}


def decisions(risk, count: int, **fixed) -> list[dict]:
    replies = []
    for _ in range(count):
        reply = risk.decide(attempt(**fixed))
        assert reply.status_code == 200
        replies.append(reply.json())
    return replies


def test_a_payer_steps_up_at_the_4th_attempt_and_is_declined_at_the_10th(risk):
    replies = decisions(risk, 10, payer=payer("payer-a"), psp_token="tok_one_card")

    assert [r["decision"] for r in replies] == ["approve"] * 3 + ["step_up"] * 6 + ["decline"]
    assert replies[3]["reason_codes"] == ["VELOCITY_ELEVATED"]
    # both codes are logged when both fire
    assert replies[9]["reason_codes"] == ["VELOCITY_EXTREME", "VELOCITY_ELEVATED"]


def test_five_cards_under_one_payer_are_caught(risk):
    replies = [
        risk.decide(attempt(payer=payer("payer-b"), payment_method={"fingerprint": f"fp-{n}"}))
        for n in range(5)
    ]

    assert [r.json()["decision"] for r in replies[:4]] == [
        "approve",
        "approve",
        "approve",
        "step_up",
    ]
    assert replies[4].json()["decision"] == "decline"
    assert "VELOCITY_EXTREME" in replies[4].json()["reason_codes"]


def test_one_card_across_payers_is_caught(risk):
    replies = [
        risk.decide(attempt(payer=payer(f"p-{n}"), payment_method={"fingerprint": "fp-shared"}))
        for n in range(10)
    ]

    assert replies[3].json()["reason_codes"] == ["VELOCITY_ELEVATED"]
    assert replies[9].json()["decision"] == "decline"


def test_the_fingerprint_is_the_method_identity_and_the_token_the_fallback(risk):
    # different tokens, one fingerprint: one method
    same_fp = [
        risk.decide(attempt(payment_method={"fingerprint": "fp-x"})).json() for _ in range(4)
    ]
    assert same_fp[3]["decision"] == "step_up"
    # no fingerprint: the same PSP token is the same method
    same_token = [risk.decide(attempt(psp_token="tok_same")).json() for _ in range(4)]
    assert same_token[3]["decision"] == "step_up"


def test_without_a_payer_reference_only_the_method_rules_apply(risk):
    # nine different cards, no payer: nothing to count per payer
    replies = decisions(risk, 9)
    assert {r["decision"] for r in replies} == {"approve"}


def test_other_merchants_do_not_share_counts(risk):
    decisions(risk, 3, payer=payer("payer-c"))
    other = risk.decide(attempt(payer=payer("payer-c"), merchant_id="merchant-2")).json()
    assert other["decision"] == "approve"


def test_attempts_older_than_the_window_stop_counting(timed_risk, clock):
    decisions(timed_risk, 3, payer=payer("payer-d"))
    clock.advance(minutes=9)
    assert timed_risk.decide(attempt(payer=payer("payer-d"))).json()["decision"] == "step_up"

    clock.advance(minutes=2)  # the first three are now 11 minutes old, the 4th is 2
    reply = timed_risk.decide(attempt(payer=payer("payer-d"))).json()

    assert reply["decision"] == "approve"  # the 4th and this one: 2 in the window


def test_a_re_ask_for_a_logged_attempt_does_not_count_again(risk):
    body = attempt(payer=payer("payer-e"))
    decisions(risk, 2, payer=payer("payer-e"))
    risk.decide(body)  # 3rd

    for _ in range(3):
        assert risk.decide(body).json()["decision"] == "approve"
    assert risk.decide(attempt(payer=payer("payer-e"))).json()["decision"] == "step_up"  # the 4th


def test_a_marked_attempt_without_a_logged_decision_is_not_counted_twice(settings, risk, clock):
    """The marker, not the log, is what stops a second count: the counts are read
    again for an attempt a crashed call counted but never logged."""
    import asyncio

    from redis.asyncio import Redis

    from risk.velocity import Velocity

    async def run():
        redis = Redis.from_url(settings.redis_url)
        velocity = Velocity(redis, clock)
        body = attempt(payer=payer("payer-f"))
        first = await velocity.count(body)
        second = await velocity.count(body)
        await redis.aclose()
        return first, second

    first, second = asyncio.run(run())
    assert first == second
    assert first.payer_attempts == 1 and first.method_attempts == 1


def test_concurrent_calls_for_one_attempt_count_once(risk):
    body = attempt(payer=payer("payer-g"))

    with ThreadPoolExecutor(8) as pool:
        replies = list(pool.map(lambda _: risk.decide(body), range(8)))
    assert {r.status_code for r in replies} == {200}

    entry = risk.client.get(f"/v1/decisions/{body['attempt_id']}").json()
    assert entry["snapshot"]["velocity"]["payer_attempts"] == 1
    assert risk.decide(attempt(payer=payer("payer-g"))).json()["decision"] == "approve"  # 2nd


def test_the_snapshot_holds_the_counts_and_the_window(risk):
    decisions(risk, 2, payer=payer("payer-h"))
    body = attempt(payer=payer("payer-h"))
    risk.decide(body)

    entry = risk.client.get(f"/v1/decisions/{body['attempt_id']}").json()

    assert entry["snapshot"]["velocity"] == {
        "window_seconds": 600,
        "method_attempts": 1,
        "payer_attempts": 3,
        "payer_distinct_methods": 3,
    }
    assert [r["rule"] for r in entry["rule_results"]] == [
        "geo_mismatch",
        "velocity_extreme",
        "velocity_elevated",
        "new_payment_method_large_amount",
        "amount_anomaly",
    ]


class TestRedisDown:
    def test_a_stopped_redis_is_503_and_not_ready(self, settings):
        with RedisContainer("redis:8") as container:
            from dataclasses import replace

            from fastapi.testclient import TestClient

            down = replace(settings, redis_url=redis_url(container))
            with TestClient(create_app(down)) as client:
                risk = Risk(client)
                assert client.get("/health").status_code == 200
                assert risk.decide(attempt()).status_code == 200
                container.get_wrapped_container().stop()

                decide = risk.decide(attempt(), validate_request=False)
                health = client.get("/health")

        assert decide.status_code == 503
        assert health.status_code == 503
        assert health.json()["status"] == "not_ready"

    def test_no_decision_is_logged_without_velocity_features(self, settings, admin):
        from dataclasses import replace

        from fastapi.testclient import TestClient

        dead = replace(settings, redis_url="redis://127.0.0.1:1")
        body = attempt()
        with TestClient(create_app(dead)) as client:
            assert client.post("/v1/decisions", json=body).status_code == 503

        count = admin.execute(
            "SELECT count(*) FROM decision WHERE attempt_id = %s", (body["attempt_id"],)
        ).fetchone()[0]
        assert count == 0
