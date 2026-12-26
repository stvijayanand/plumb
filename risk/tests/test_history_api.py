"""The payer's history at the HTTP API: what the consumer wrote to Redis is read in
the decision call, held in the snapshot, and the two history rules decide from it."""

import asyncio
import uuid

import pytest
from redis.asyncio import Redis

from risk.history import History
from tests.conftest import attempt

PAYER = {"reference": "payer-h"}
CARD = {"fingerprint": "fp-known"}


@pytest.fixture
def paid(settings):
    """Records a payment that went through, as the features consumer does."""

    def record(amount_cents=10_000, *, payer="payer-h", fingerprint="fp-known", payment_id=None):
        async def go():
            redis = Redis.from_url(settings.redis_url)
            try:
                await History(redis).record(
                    payment_id=payment_id or str(uuid.uuid4()),
                    merchant_id="merchant-1",
                    payer_reference=payer,
                    fingerprint=fingerprint,
                    amount_cents=amount_cents,
                )
            finally:
                await redis.aclose()

        asyncio.run(go())

    return record


def snapshot_of(admin, attempt_id: str) -> dict:
    (snapshot,) = admin.execute(
        "SELECT snapshot FROM decision WHERE attempt_id = %s", (attempt_id,)
    ).fetchone()
    return snapshot


def test_a_large_amount_on_an_unfamiliar_payment_method_steps_up(risk, admin):
    body = attempt(amount_cents=100_000, payer=PAYER, payment_method=CARD)

    reply = risk.decide(body).json()

    assert (reply["decision"], reply["reason_codes"]) == (
        "step_up",
        ["NEW_PAYMENT_METHOD_LARGE_AMOUNT"],
    )
    assert snapshot_of(admin, body["attempt_id"])["history"] == {
        "payment_method_paid_before": False,
        "payer_amounts_cents": [],
    }


def test_a_familiar_payment_method_does_not_fire(risk, paid, admin):
    paid(10_000)
    body = attempt(amount_cents=100_000, payer=PAYER, payment_method=CARD)

    reply = risk.decide(body).json()

    assert reply["decision"] == "approve"
    # the snapshot alone shows why: one prior payment, with this method
    assert snapshot_of(admin, body["attempt_id"])["history"] == {
        "payment_method_paid_before": True,
        "payer_amounts_cents": [10_000],
    }


def test_the_history_is_the_payers_own_within_the_merchant(risk, paid):
    paid(10_000, payer="someone-else")

    reply = risk.decide(attempt(amount_cents=100_000, payer=PAYER, payment_method=CARD)).json()

    assert reply["reason_codes"] == ["NEW_PAYMENT_METHOD_LARGE_AMOUNT"]


def test_neither_history_rule_is_evaluated_without_a_payer_reference(risk, admin):
    body = attempt(amount_cents=900_000, payment_method=CARD)

    assert risk.decide(body).json()["decision"] == "approve"
    assert snapshot_of(admin, body["attempt_id"])["history"] == {
        "payment_method_paid_before": None,
        "payer_amounts_cents": None,
    }


def test_the_new_payment_method_rule_is_not_evaluated_without_a_fingerprint(risk, admin):
    body = attempt(amount_cents=100_000, payer=PAYER)

    assert risk.decide(body).json()["decision"] == "approve"
    assert snapshot_of(admin, body["attempt_id"])["history"]["payment_method_paid_before"] is None


def test_an_amount_over_five_times_the_median_of_three_payments_goes_to_review(risk, paid):
    for _ in range(3):
        paid(10_000)

    reply = risk.decide(attempt(amount_cents=50_001, payer=PAYER, payment_method=CARD)).json()

    assert (reply["decision"], reply["reason_codes"]) == ("review", ["AMOUNT_ANOMALY"])


def test_two_payments_are_not_enough_history(risk, paid):
    paid(10_000)
    paid(10_000)

    reply = risk.decide(attempt(amount_cents=50_001, payer=PAYER, payment_method=CARD)).json()

    assert reply["decision"] == "approve"


def test_the_same_payment_recorded_twice_counts_once(paid, risk, admin):
    payment_id = str(uuid.uuid4())
    paid(10_000, payment_id=payment_id)
    paid(10_000, payment_id=payment_id)
    body = attempt(payer=PAYER, payment_method=CARD)

    risk.decide(body)

    assert snapshot_of(admin, body["attempt_id"])["history"]["payer_amounts_cents"] == [10_000]


def test_the_sample_keeps_the_last_50_amounts(risk, paid, admin):
    for n in range(1, 56):
        paid(n * 100)
    body = attempt(payer=PAYER, payment_method=CARD)

    risk.decide(body)

    sample = snapshot_of(admin, body["attempt_id"])["history"]["payer_amounts_cents"]
    assert sorted(sample) == [n * 100 for n in range(6, 56)]


def test_a_payment_without_a_payer_adds_only_to_its_payment_methods_history(paid, redis):
    paid(10_000, payer=None)

    keys = sorted(k.decode().split(":")[2] for k in redis.get_client().keys("history:*"))
    assert keys == ["applied", "method-amounts"]
