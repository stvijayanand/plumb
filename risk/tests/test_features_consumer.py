"""The features consumer against Testcontainers Kafka, Postgres and Redis: what it
learns from `payments`, what it ignores, and what it does with a duplicate, a poison
event and a Redis that was lost."""

import asyncio
import json
import threading
import time
import uuid
from dataclasses import replace

import jsonschema
import pytest
from confluent_kafka import Producer
from confluent_kafka.admin import AdminClient, NewTopic
from fastapi.testclient import TestClient
from redis.asyncio import Redis
from testcontainers.community.kafka import KafkaContainer

from risk import consumer
from risk.app import create_app
from risk.history import History
from tests.conftest import REPO, Risk
from tests.test_metrics_api import scrape

EVENT_SCHEMA = json.loads(
    (REPO / "schemas" / "events" / "payment.updated.v3.schema.json").read_text()
)
PAYER = "payer-k"
CARD = "fp-card"


@pytest.fixture(scope="session")
def kafka():
    with KafkaContainer().with_kraft() as container:
        yield container


@pytest.fixture
def topic(kafka):
    """A fresh one-partition `payments` topic, so the consumer sees events in the order
    they were sent."""
    name = f"payments-{uuid.uuid4().hex[:8]}"
    admin = AdminClient({"bootstrap.servers": kafka.get_bootstrap_server()})
    admin.create_topics([NewTopic(name, num_partitions=1, replication_factor=1)])[name].result(30)
    return name


@pytest.fixture
def producer(kafka, topic):
    p = Producer({"bootstrap.servers": kafka.get_bootstrap_server(), "enable.idempotence": True})

    def send(event: dict | bytes):
        value = event if isinstance(event, bytes) else json.dumps(event).encode()
        p.produce(topic, value=value, key=b"k")
        p.flush(30)

    return send


@pytest.fixture
def features(settings, kafka, topic, admin):
    admin.execute("DELETE FROM inbox")
    admin.execute("DELETE FROM dead_letter")
    return replace(
        settings,
        kafka_bootstrap_servers=kafka.get_bootstrap_server(),
        payments_topic=topic,
        consumer_group=f"risk-features-{uuid.uuid4().hex[:8]}",
    )


class Running:
    """A consumer running in a thread, as the process would."""

    def __init__(self, settings, **kwargs):
        self._stop = threading.Event()
        self._thread = threading.Thread(
            target=consumer.FeaturesConsumer(settings, backoff_seconds=0.05, **kwargs).run,
            args=(self._stop,),
            daemon=True,
        )
        self._thread.start()

    def stop(self):
        self._stop.set()
        self._thread.join(30)


@pytest.fixture
def run_consumer(features):
    started: list[Running] = []

    def start(settings=features, **kwargs) -> Running:
        started.append(Running(settings, **kwargs))
        return started[-1]

    yield start
    for r in started:
        r.stop()


def payment_event(
    state="captured",
    *,
    method="card",
    amount=10_000,
    payer=PAYER,
    fingerprint=CARD,
    payment_id=None,
    event_id=None,
) -> dict:
    payment_id = payment_id or str(uuid.uuid4())
    payload = {
        "payment_id": payment_id,
        "merchant_id": "merchant-1",
        "method": method,
        "amount": amount,
        "currency": "USD",
        "invoice_reference": "inv-1",
        "state": state,
        "transition": {"from": "authorized", "to": state},
        "amounts": {"authorized": amount, "captured": amount, "refunded": 0},
        "attempts": [],
        "version": 3,
    }
    if payer:
        payload["payer"] = {"reference": payer}
    if fingerprint:
        payload["payment_method"] = {"fingerprint": fingerprint}
    jsonschema.Draft202012Validator(
        EVENT_SCHEMA, format_checker=jsonschema.FormatChecker()
    ).validate(payload)
    return {
        "event_id": event_id or str(uuid.uuid4()),
        "type": "payment.updated",
        "schema_version": 3,
        "aggregate_type": "payment",
        "aggregate_id": payment_id,
        "aggregate_version": 3,
        "occurred_at": "2026-01-01T00:00:00Z",
        "traceparent": "",
        "payload": payload,
    }


def history_of(settings, payer=PAYER, fingerprint=CARD) -> dict:
    async def read():
        redis = Redis.from_url(settings.redis_url)
        try:
            return await History(redis).read(
                {
                    "merchant_id": "merchant-1",
                    "payer": {"reference": payer},
                    "payment_method": {"fingerprint": fingerprint},
                }
            )
        finally:
            await redis.aclose()

    return asyncio.run(read())


def eventually(check, *, timeout=60.0):
    deadline = time.monotonic() + timeout
    while True:
        value = check()
        if value:
            return value
        if time.monotonic() > deadline:
            raise AssertionError("timed out waiting for the consumer")
        time.sleep(0.2)


def amounts(settings, **who) -> list[int]:
    return sorted(history_of(settings, **who)["payer_amounts_cents"])


def test_a_captured_card_payment_and_a_succeeded_ach_payment_become_history(
    features, producer, run_consumer
):
    producer(payment_event("captured", method="card", amount=10_000, fingerprint="fp-card"))
    producer(payment_event("succeeded", method="ach", amount=20_000, fingerprint="fp-bank"))
    run_consumer()

    eventually(lambda: amounts(features) == [10_000, 20_000])
    assert history_of(features, fingerprint="fp-card")["payment_method_paid_before"] is True
    assert history_of(features, fingerprint="fp-bank")["payment_method_paid_before"] is True


def test_attempts_that_did_not_go_through_are_not_history(features, producer, run_consumer):
    producer(payment_event("declined", amount=1_000, fingerprint="fp-declined"))
    producer(payment_event("failed", method="ach", amount=2_000, fingerprint="fp-failed"))
    producer(payment_event("authorized", amount=3_000, fingerprint="fp-authorized"))
    # a card is not "through" at succeeded, nor an ACH debit at captured
    producer(payment_event("succeeded", method="card", amount=4_000, fingerprint="fp-odd"))
    producer(payment_event("captured", method="ach", amount=5_000, fingerprint="fp-odd2"))
    producer(payment_event("captured", amount=7_000, fingerprint="fp-marker"))
    run_consumer()

    eventually(lambda: amounts(features) == [7_000])
    for fingerprint in ("fp-declined", "fp-failed", "fp-authorized", "fp-odd", "fp-odd2"):
        assert history_of(features, fingerprint=fingerprint)["payment_method_paid_before"] is False


def test_a_duplicate_event_changes_nothing(features, producer, run_consumer, admin):
    event = payment_event(amount=10_000)
    producer(event)
    producer(event)  # the relay resent it
    producer(payment_event(amount=30_000))
    run_consumer()

    eventually(lambda: amounts(features) == [10_000, 30_000])
    time.sleep(1)
    assert amounts(features) == [10_000, 30_000]
    assert admin.execute("SELECT count(*) FROM inbox").fetchone() == (2,)


def test_the_same_payment_under_two_event_ids_counts_once(features, producer, run_consumer):
    payment_id = str(uuid.uuid4())
    producer(payment_event(amount=10_000, payment_id=payment_id))
    producer(payment_event(amount=10_000, payment_id=payment_id))
    producer(payment_event(amount=30_000))
    run_consumer()

    eventually(lambda: amounts(features) == [10_000, 30_000])


def test_a_payment_without_a_payer_teaches_nothing_about_a_payer(features, producer, run_consumer):
    producer(payment_event(payer=None, amount=9_000))
    producer(payment_event(amount=10_000))
    run_consumer()

    eventually(lambda: amounts(features) == [10_000])


def test_a_poison_event_is_parked_and_the_consumer_carries_on(
    features, producer, run_consumer, admin
):
    producer(b"{not json")
    bad = payment_event(amount=1)
    bad["payload"]["amount"] = "ten dollars"  # a producer bug: the schema says integer
    producer(bad)
    producer(payment_event(amount=10_000))
    run_consumer()

    eventually(lambda: amounts(features) == [10_000])
    parked = admin.execute("SELECT event_id, error FROM dead_letter ORDER BY id").fetchall()
    assert len(parked) == 2
    assert parked[0][0] is None
    assert parked[1][0] == bad["event_id"]
    assert "ten dollars" in parked[1][1]


class FlakyHistory(History):
    """A Redis write path that fails until it is fixed."""

    broken = True  # the cause; a test fixes it by clearing this

    async def record(self, **kwargs):
        if self.broken:
            raise ConnectionError("redis write failed")
        return await super().record(**kwargs)


def test_redrive_applies_parked_events_once_the_cause_is_fixed(
    features, producer, run_consumer, admin
):
    FlakyHistory.broken = True
    event = payment_event(amount=10_000)
    producer(event)
    producer(payment_event("declined"))
    run_consumer(history=FlakyHistory, max_attempts=2)
    eventually(lambda: admin.execute("SELECT count(*) FROM dead_letter").fetchone() == (1,))
    assert amounts(features) == []
    # parked, not applied: nothing in the inbox, so the redrive is not a duplicate
    assert admin.execute("SELECT count(*) FROM inbox").fetchone() == (0,)

    FlakyHistory.broken = False
    assert asyncio.run(consumer.redrive(features, FlakyHistory)) == (1, 0)
    assert amounts(features) == [10_000]
    # a second redrive finds nothing parked, and applying again would change nothing
    assert asyncio.run(consumer.redrive(features, FlakyHistory)) == (0, 0)
    assert amounts(features) == [10_000]
    assert admin.execute(
        "SELECT count(*) FROM dead_letter WHERE redriven_at IS NULL"
    ).fetchone() == (0,)


def test_redrive_leaves_an_event_that_still_fails_parked(features, producer, run_consumer, admin):
    bad = payment_event()
    bad["payload"]["amount"] = "ten dollars"
    producer(bad)
    run_consumer()
    eventually(lambda: admin.execute("SELECT count(*) FROM dead_letter").fetchone() == (1,))

    assert asyncio.run(consumer.redrive(features)) == (0, 1)
    assert admin.execute(
        "SELECT count(*) FROM dead_letter WHERE redriven_at IS NULL"
    ).fetchone() == (1,)


def test_losing_redis_and_restarting_the_consumer_rebuilds_the_history(
    features, producer, run_consumer, redis
):
    producer(payment_event(amount=10_000))
    producer(payment_event(amount=20_000))
    first = run_consumer()
    eventually(lambda: amounts(features) == [10_000, 20_000])
    first.stop()

    redis.get_client().flushall()  # Redis lost: the inbox still says these were applied
    assert amounts(features) == []
    run_consumer()  # the same consumer group, restarted

    eventually(lambda: amounts(features) == [10_000, 20_000])


def test_a_restart_with_the_history_intact_applies_nothing_again(
    features, producer, run_consumer, admin
):
    producer(payment_event(amount=10_000))
    first = run_consumer()
    eventually(lambda: amounts(features) == [10_000])
    first.stop()
    producer(payment_event(amount=20_000))
    run_consumer()

    eventually(lambda: amounts(features) == [10_000, 20_000])
    assert admin.execute("SELECT count(*) FROM inbox").fetchone() == (2,)


PARKED = ("risk_features_parked_events", ())


@pytest.fixture
def served(features):
    """The risk API, configured with the consumer's topic and group."""
    with TestClient(create_app(features)) as c:
        yield Risk(c)


def test_metrics_count_the_events_parked_until_they_are_redriven(
    features, producer, run_consumer, served
):
    assert scrape(served)[PARKED] == 0
    FlakyHistory.broken = True
    producer(payment_event(amount=10_000))
    producer(payment_event("declined"))  # processes: it teaches nothing
    run_consumer(history=FlakyHistory, max_attempts=2)

    eventually(lambda: scrape(served)[PARKED] == 1)

    FlakyHistory.broken = False
    asyncio.run(consumer.redrive(features, FlakyHistory))
    assert scrape(served)[PARKED] == 0


LAG = ("risk_features_consumer_lag", (("partition", "0"),))


def test_metrics_report_the_consumers_lag_even_while_it_is_stopped(
    features, producer, run_consumer, served
):
    producer(payment_event(amount=10_000))
    producer(b"{not json")
    assert scrape(served)[LAG] == 2  # never consumed: the whole topic is behind

    first = run_consumer()
    eventually(lambda: scrape(served)[LAG] == 0)  # one applied, one parked: both passed
    assert scrape(served)[PARKED] == 1

    first.stop()
    producer(payment_event(amount=20_000))
    assert scrape(served)[LAG] == 1


def test_metrics_leave_out_what_cannot_be_read(settings):
    nowhere = replace(
        settings,
        database_url="postgresql://risk_app:risk_app@localhost:1/risk",
        kafka_bootstrap_servers="localhost:1",
        db_timeout_seconds=0.5,
        kafka_timeout_seconds=0.5,
    )
    with TestClient(create_app(nowhere)) as c:
        samples = scrape(Risk(c))  # still a 200

    assert ("risk_decision_duration_seconds_count", ()) in samples
    assert not [name for name, _ in samples if name.startswith("risk_features_")]


def test_metrics_report_lag_for_each_partition(features, kafka, served):
    name = f"payments-{uuid.uuid4().hex[:8]}"
    servers = {"bootstrap.servers": kafka.get_bootstrap_server()}
    admin_client = AdminClient(servers)  # held: collecting it kills the request
    admin_client.create_topics([NewTopic(name, 3, 1)])[name].result(30)
    producer = Producer(servers)
    for partition in (0, 2, 2):
        producer.produce(name, value=b"{}", partition=partition)
    producer.flush(30)

    with TestClient(create_app(replace(features, payments_topic=name))) as c:
        samples = scrape(Risk(c))

    lags = {
        labels[0][1]: value
        for (metric, labels), value in samples.items()
        if metric == "risk_features_consumer_lag"
    }
    assert lags == {"0": 1, "1": 0, "2": 2}


def test_a_dead_letter_query_that_fails_does_not_fail_the_scrape(served, admin):
    admin.execute("REVOKE SELECT ON dead_letter FROM risk_app")
    try:
        samples = scrape(served)
    finally:
        admin.execute("GRANT SELECT ON dead_letter TO risk_app")

    assert PARKED not in samples
    assert ("risk_decision_duration_seconds_count", ()) in samples
