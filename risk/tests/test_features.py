"""The payer's activity in the snapshot, through the API, and the fraud model's features."""

import uuid
from math import isnan

from risk import features, replay, rule_sets
from tests.conftest import attempt

PAYER = {"reference": "payer-f"}


def snapshot_of(risk, body) -> dict:
    assert risk.decide(body).status_code == 200
    return risk.client.get(f"/v1/decisions/{body['attempt_id']}").json()["snapshot"]


def pay(amount_cents=1_000, **overrides) -> dict:
    return attempt(payer=PAYER, amount_cents=amount_cents, **overrides)


def test_activity_counts_and_sums_each_window_with_the_attempt_itself(timed_risk, clock):
    assert snapshot_of(timed_risk, pay(100))["activity"] == {
        "attempts_1h": 1,
        "amount_cents_1h": 100,
        "attempts_24h": 1,
        "amount_cents_24h": 100,
        "attempts_7d": 1,
        "amount_cents_7d": 100,
        "seconds_since_previous_attempt": None,
    }
    clock.advance(days=6)
    snapshot_of(timed_risk, pay(200))
    clock.advance(hours=23)
    snapshot_of(timed_risk, pay(400))
    clock.advance(minutes=59, seconds=30)

    assert snapshot_of(timed_risk, pay(800))["activity"] == {
        "attempts_1h": 2,
        "amount_cents_1h": 1_200,
        "attempts_24h": 3,
        "amount_cents_24h": 1_400,
        "attempts_7d": 4,
        "amount_cents_7d": 1_500,
        "seconds_since_previous_attempt": 3570.0,
    }
    clock.advance(seconds=31)  # the first is now over 7 days old
    assert snapshot_of(timed_risk, pay(1))["activity"]["amount_cents_7d"] == 1_401


def test_another_payers_attempts_are_not_activity(risk):
    snapshot_of(risk, pay())
    other = attempt(payer={"reference": "someone-else"})
    assert snapshot_of(risk, other)["activity"]["attempts_7d"] == 1
    assert snapshot_of(risk, attempt())["activity"] is None  # no payer reference


def test_a_re_ask_is_not_activity(risk):
    body = pay()
    risk.decide(body)
    risk.decide(body)
    assert snapshot_of(risk, pay())["activity"]["attempts_7d"] == 2


def test_activity_stops_at_its_cap(timed_risk, clock, monkeypatch):
    monkeypatch.setattr("risk.velocity.ACTIVITY_CAP", 3)
    for amount in (1, 2, 4, 8):
        last = pay(amount)
        snapshot = snapshot_of(timed_risk, last)
        clock.advance(seconds=1)
    assert snapshot["activity"]["attempts_7d"] == 3
    assert snapshot["activity"]["amount_cents_7d"] == 14  # the oldest dropped out


def test_features_follow_from_the_snapshot():
    values = features.features(
        {
            "request": {"amount_cents": 30_000},
            "velocity": {"payer_attempts": 2},
            "activity": {
                "attempts_1h": 3,
                "amount_cents_1h": 31_000,
                "attempts_24h": 4,
                "amount_cents_24h": 32_000,
                "attempts_7d": 5,
                "amount_cents_7d": 33_050,
                "seconds_since_previous_attempt": 12.5,
            },
            "history": {"payer_amounts_cents": [10_000, 20_000, 60_000]},
        }
    )
    assert values == {
        "amount": 300.0,
        "attempts_10m": 2.0,
        "attempts_1h": 3.0,
        "attempts_24h": 4.0,
        "attempts_7d": 5.0,
        "amount_1h": 310.0,
        "amount_24h": 320.0,
        "amount_7d": 330.5,
        "seconds_since_previous_attempt": 12.5,
        "payments_known": 3.0,
        "median_payment": 200.0,
        "amount_to_median": 1.5,
        "amount_to_largest": 0.5,
    }
    assert tuple(values) == features.NAMES


def test_what_the_snapshot_does_not_know_is_nan(risk):
    values = features.features(snapshot_of(risk, attempt()))  # no payer reference
    assert values.pop("amount") == 125.0
    assert all(isnan(v) for v in values.values())


def test_a_decision_logged_before_activity_still_replays_and_has_features(risk):
    body = pay(150_000, payment_method={"fingerprint": "fp-new"})
    risk.decide(body)
    entry = risk.client.get(f"/v1/decisions/{body['attempt_id']}").json()
    del entry["snapshot"]["activity"]

    assert entry["reason_codes"] == ["NEW_PAYMENT_METHOD_LARGE_AMOUNT"]
    assert replay.replay_entry(entry)["match"]
    assert isnan(features.features(entry["snapshot"])["attempts_7d"])


def test_no_released_rule_reads_activity(risk):
    """Changing it changes no decision, in any released rule set."""
    snapshot = snapshot_of(risk, pay(merchant_id=f"m-{uuid.uuid4()}"))
    busy = snapshot | {"activity": {k: 10**9 for k in snapshot["activity"]}}
    for version in rule_sets.RELEASED:
        assert rule_sets.evaluate(version, snapshot) == rule_sets.evaluate(version, busy)
