"""Property test for the gate's "any decision replayable" (#146 G).

Hypothesis drives the risk HTTP API with random sequences: attempts across payers,
payment methods (with and without a fingerprint), amounts, countries, card and ACH;
steps of the wall clock; payments that went through, fed to the features consumer's
`apply`; and re-asks of earlier attempt ids. After each sequence it checks the decision
log: every decision replays to itself (per attempt and through the batch replay), is
the most restrictive action that fired, and every attempt was counted exactly once. A
challenger then scores each one from its outbox event, twice: one shadow decision each, which
replays too.

Every example gets its own merchant, so velocity counts and history never leak between
examples. The run is deterministic and bounded; a failure reports the shrunk sequence.
"""

import asyncio
import json
import uuid
from datetime import UTC, datetime
from itertools import count

import psycopg
from fastapi.testclient import TestClient
from hypothesis import HealthCheck, event, given
from hypothesis import settings as hypothesis_settings
from hypothesis import strategies as st
from redis.asyncio import Redis

from risk import consumer, replay, shadow
from risk.app import create_app
from risk.config import ShadowSettings
from risk.history import History
from tests.conftest import Risk, attempt

MAX_EXAMPLES = 100
WINDOW_MS = 600 * 1000

# Written out here, not read from the code under test.
SEVERITY = ["decline", "review", "step_up", "approve"]
ACTION_OF_REASON = {
    "GEO_MISMATCH": "step_up",
    "VELOCITY_EXTREME": "decline",
    "VELOCITY_ELEVATED": "step_up",
    "NEW_PAYMENT_METHOD_LARGE_AMOUNT": "step_up",
    "AMOUNT_ANOMALY": "review",
}

PAYERS = [None, "payer-a", "payer-b"]
# (psp token, fingerprint): the same token with no fingerprint is counted by the token.
METHODS = [("tok-1", "fp-1"), ("tok-2", None), ("tok-3", "fp-3")]
COUNTRIES = [None, "US", "BR"]
AMOUNTS = st.one_of(
    st.sampled_from([1_000, 5_000, 50_000, 100_000, 500_000]), st.integers(1, 2_000_000)
)

attempts_op = st.fixed_dictionaries(
    {
        "op": st.just("attempt"),
        "payer": st.integers(0, len(PAYERS) - 1),
        "method": st.integers(0, len(METHODS) - 1),
        "kind": st.sampled_from(["card", "card", "ach"]),
        "amount": AMOUNTS,
        "payer_country": st.sampled_from(COUNTRIES),
        "card_country": st.sampled_from(COUNTRIES),
    }
)
history_op = st.fixed_dictionaries(
    {
        "op": st.just("history"),
        "payer": st.integers(0, len(PAYERS) - 1),
        "method": st.integers(0, len(METHODS) - 1),
        "amount": st.sampled_from([1_000, 5_000, 20_000]),
        "times": st.integers(1, 4),  # payments that went through, in a row
        "again": st.booleans(),  # the same event delivered twice
    }
)
# A card-testing burst: several attempts in a row with one payment method.
burst_op = st.fixed_dictionaries(
    {"op": st.just("burst"), "times": st.integers(2, 12), "attempt": attempts_op}
)
reask_op = st.fixed_dictionaries({"op": st.just("reask"), "which": st.integers(0, 10_000)})
step_op = st.fixed_dictionaries(
    {"op": st.just("step"), "seconds": st.sampled_from([0, 0, 1, 1, 30, 300, 599, 600, 601, 1_200])}
)
SEQUENCES = st.lists(
    st.one_of(*[attempts_op] * 6, *[history_op] * 3, burst_op, reask_op, step_op),
    max_size=40,
)

_merchants = count()
_ids = count()
_RUN = uuid.uuid4()

# What the whole test run reached; the test fails if any of it is never reached.
reached: dict[str, set] = {"reason_codes": set(), "decisions": set(), "reasks": set()}


def _uuid() -> str:
    return str(uuid.uuid5(_RUN, str(next(_ids))))


def _request(merchant: str, step: dict) -> dict:
    token, fingerprint = METHODS[step["method"]]
    body = attempt(
        attempt_id=_uuid(),
        payment_id=_uuid(),
        merchant_id=merchant,
        method=step["kind"],
        amount_cents=step["amount"],
        psp_token=token,
    )
    payer = {}
    if PAYERS[step["payer"]]:
        payer["reference"] = PAYERS[step["payer"]]
    if step["payer_country"]:
        payer["country"] = step["payer_country"]
    if payer:
        body["payer"] = payer
    method = {}
    if fingerprint:
        method["fingerprint"] = fingerprint
    if step["card_country"]:
        method["country"] = step["card_country"]
    if method:
        body["payment_method"] = method
    return body


def _payment_went_through(merchant: str, step: dict) -> bytes:
    """A `payment.updated` for a card payment that was captured."""
    payment_id = _uuid()
    payload = {
        "payment_id": payment_id,
        "merchant_id": merchant,
        "method": "card",
        "amount": step["amount"],
        "transition": {"from": "authorized", "to": "captured"},
    }
    if PAYERS[step["payer"]]:
        payload["payer"] = {"reference": PAYERS[step["payer"]]}
    if METHODS[step["method"]][1]:
        payload["payment_method"] = {"fingerprint": METHODS[step["method"]][1]}
    return json.dumps({"event_id": _uuid(), "type": "payment.updated", "payload": payload}).encode()


class Features:
    """The features consumer's `apply`, on a connection and a Redis of its own."""

    def __init__(self, cfg):
        self.loop = asyncio.new_event_loop()
        self.redis = Redis.from_url(cfg.redis_url)
        self.history = History(self.redis)
        self.conn = self.loop.run_until_complete(
            psycopg.AsyncConnection.connect(cfg.database_url, autocommit=True)
        )

    def apply(self, value: bytes) -> None:
        self.loop.run_until_complete(consumer.apply(self.conn, self.history, value))

    def close(self) -> None:
        self.loop.run_until_complete(self.conn.close())
        self.loop.run_until_complete(self.redis.aclose())
        self.loop.close()


class Shadow:
    """The shadow scorer's `apply`, on a connection of its own: rules-v3 with the model."""

    def __init__(self, cfg):
        self.loop = asyncio.new_event_loop()
        self.scorer = shadow.EventScorer(
            ShadowSettings(cfg.database_url, "unused", rule_set="rules-v3", model="fraud-v1")
        )
        self.conn = self.loop.run_until_complete(
            psycopg.AsyncConnection.connect(cfg.database_url, autocommit=True)
        )

    def score(self, attempt_ids: list[str]) -> None:
        """Applies each attempt's live event, as the relay would send it."""
        self.loop.run_until_complete(self._score(attempt_ids))

    async def _score(self, attempt_ids: list[str]) -> None:
        rows = await (
            await self.conn.execute(
                "SELECT payload FROM outbox WHERE payload->>'attempt_id' = ANY(%s)"
                " AND NOT payload ? 'role'",
                (attempt_ids,),
            )
        ).fetchall()
        assert len(rows) == len(attempt_ids)
        for (payload,) in rows:
            value = json.dumps({"type": "risk.decision", "payload": payload}).encode()
            assert await self.scorer.apply(self.conn, value) is True
            assert await self.scorer.apply(self.conn, value) is False  # delivered twice

    def close(self) -> None:
        self.loop.run_until_complete(self.conn.close())
        self.loop.close()


def _check_shadows(cfg, shadows: Shadow, asked) -> None:
    mine = sorted(body["attempt_id"] for body, _, _ in asked)
    shadows.score(mine)
    with psycopg.connect(cfg.database_url) as conn:
        rows = conn.execute(
            "SELECT attempt_id::text, s.decision, s.reason_codes, d.decision, d.reason_codes"
            " FROM shadow_decision s JOIN decision d USING (attempt_id)"
            " WHERE attempt_id = ANY(%s::uuid[]) ORDER BY attempt_id::text",
            (mine,),
        ).fetchall()
    assert [r[0] for r in rows] == mine, "not one shadow decision for each attempt"
    # the champion's own rules, and no score thresholds: nothing to differ by
    assert all(r[1:3] == r[3:5] for r in rows)
    bad = replay.replay_log(cfg.database_url)
    assert not [m for m in bad if m.split()[0] in mine], "batch replay mismatch"


class Expected:
    """Velocity counts worked out from the sequence alone: an attempt asked for the
    first time counts once, in a window of the last 600 s (inclusive)."""

    def __init__(self):
        self.counted: list[dict] = []

    def counts_for(self, now_ms: int, body: dict) -> dict:
        method_id = (body.get("payment_method") or {}).get("fingerprint") or body["psp_token"]
        payer = (body.get("payer") or {}).get("reference")
        self.counted.append({"at": now_ms, "method": method_id, "payer": payer})
        window = [c for c in self.counted if c["at"] >= now_ms - WINDOW_MS]
        out = {
            "window_seconds": 600,
            "method_attempts": sum(c["method"] == method_id for c in window),
            "payer_attempts": None,
            "payer_distinct_methods": None,
        }
        if payer:
            theirs = [c for c in window if c["payer"] == payer]
            out["payer_attempts"] = len(theirs)
            out["payer_distinct_methods"] = len({c["method"] for c in theirs})
        return out


def _now_ms(clock) -> int:
    return int(clock().timestamp() * 1000)


def test_every_decision_replays_is_the_most_restrictive_and_counts_each_attempt_once(
    settings, clock
):
    cfg = settings
    clock.t = datetime(2026, 1, 1, tzinfo=UTC)
    reached["reason_codes"].clear()
    reached["decisions"].clear()
    reached["reasks"].clear()

    with TestClient(create_app(cfg, now=clock)) as client:
        risk = Risk(client)
        features = Features(cfg)
        shadows = Shadow(cfg)
        try:

            @hypothesis_settings(
                max_examples=MAX_EXAMPLES,
                deadline=None,
                derandomize=True,
                database=None,
                suppress_health_check=list(HealthCheck),
            )
            @given(SEQUENCES)
            def run(sequence):
                merchant = f"merchant-{next(_merchants)}-{_RUN.hex[:8]}"
                expected = Expected()
                asked: list[tuple[dict, dict, dict]] = []  # body, reply, expected counts
                for step in sequence:
                    if step["op"] == "step":
                        clock.advance(seconds=step["seconds"])
                    elif step["op"] == "history":
                        for _ in range(step["times"]):
                            value = _payment_went_through(merchant, step)
                            features.apply(value)
                            if step["again"]:
                                features.apply(value)
                    elif step["op"] in ("attempt", "burst"):
                        template = step.get("attempt", step)
                        for _ in range(step.get("times", 1)):
                            body = _request(merchant, template)
                            counts = expected.counts_for(_now_ms(clock), body)
                            reply = risk.decide(body)
                            assert reply.status_code == 200, reply.text
                            asked.append((body, reply.json(), counts))
                    elif asked:  # a re-ask of an earlier attempt id
                        body, first, _ = asked[step["which"] % len(asked)]
                        clock.advance(seconds=1)
                        again = risk.decide(body)
                        assert again.status_code == 200
                        assert again.json() == first, "a re-ask must return the logged decision"
                        reached["reasks"].add("reask")
                        event("re-ask of an earlier attempt")

                _check_log(client, cfg, asked)
                _check_shadows(cfg, shadows, asked)

            run()
        finally:
            features.close()
            shadows.close()

    assert reached["reasks"], "no example re-asked an attempt"
    assert reached["decisions"] == set(SEVERITY), f"decisions reached: {reached['decisions']}"
    assert reached["reason_codes"] == set(ACTION_OF_REASON), (
        f"rules that fired: {reached['reason_codes']}"
    )


def _check_log(client, cfg, asked) -> None:
    mine = {body["attempt_id"] for body, _, _ in asked}

    # The batch replay reads these rows (each attempt is in the log once), and none of
    # them is among its mismatches.
    with psycopg.connect(cfg.database_url) as conn:
        rows = conn.execute(
            "SELECT attempt_id::text FROM decision WHERE attempt_id = ANY(%s::uuid[])",
            (sorted(mine),),
        ).fetchall()
    assert sorted(r[0] for r in rows) == sorted(mine), "an attempt is missing or logged twice"
    assert not mine & set(replay.replay_log(cfg.database_url)), "batch replay mismatch"

    for body, reply, counts in asked:
        entry = client.get(f"/v1/decisions/{body['attempt_id']}").json()

        replayed = client.post(f"/v1/decisions/{body['attempt_id']}/replay").json()
        assert replayed["match"] is True, replayed
        assert replayed["replayed"]["decision"] == entry["decision"]
        assert replayed["replayed"]["reason_codes"] == entry["reason_codes"]

        fired = [r for r in entry["rule_results"] if r["status"] == "fired"]
        actions = {r["action"] for r in fired}
        assert entry["decision"] == next((a for a in SEVERITY if a in actions), "approve")
        assert entry["reason_codes"] == [r["reason_code"] for r in fired]
        assert {r["reason_code"]: r["action"] for r in fired}.items() <= ACTION_OF_REASON.items()

        assert entry["snapshot"]["velocity"] == counts, "attempt not counted exactly once"
        assert reply["decision"] == entry["decision"]
        assert reply["reason_codes"] == entry["reason_codes"]

        reached["decisions"].add(entry["decision"])
        for code in entry["reason_codes"]:
            reached["reason_codes"].add(code)
            event(f"rule fired: {code}")
        event(f"decision: {entry['decision']}")
