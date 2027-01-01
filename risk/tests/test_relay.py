"""The outbox relay against Testcontainers Postgres and Kafka: decisions made through the
API reach `risk.decisions`, whatever stops the relay, Kafka or its lock on the way."""

import json
import threading
import time
import uuid
from contextlib import closing
from dataclasses import replace

import jsonschema
import psycopg
import pytest
from confluent_kafka import OFFSET_BEGINNING, Consumer, KafkaException, TopicPartition
from confluent_kafka.admin import AdminClient

from risk.config import RelaySettings
from risk.relay import LOCK_CONNECTION_NAME, Relay
from tests.conftest import REPO, _dsn, attempt
from tests.test_metrics_api import scrape

TOPIC = "risk.decisions"
EVENT_SCHEMA = jsonschema.Draft202012Validator(
    json.loads((REPO / "schemas" / "events" / "risk.decision.v1.schema.json").read_text()),
    format_checker=jsonschema.FormatChecker(),
)
AGE = ("risk_outbox_oldest_unpublished_age_seconds", ())


@pytest.fixture
def superuser(postgres):
    """The database's superuser: it empties the outbox, and can end another role's session."""
    dsn = _dsn(postgres, "postgres")
    with psycopg.connect(dsn, autocommit=True, options="-c search_path=risk") as conn:
        conn.execute("DELETE FROM outbox")
        yield conn


@pytest.fixture
def relay_settings(migrated, kafka, superuser) -> RelaySettings:
    return RelaySettings(
        database_url=_dsn(migrated, "risk_relay"),
        kafka_bootstrap_servers=kafka.get_bootstrap_server(),
        poll_interval_seconds=0.1,
        send_timeout_seconds=20,
    )


@pytest.fixture
def relay(relay_settings):
    with closing(Relay(relay_settings)) as r:
        yield r


@pytest.fixture
def published(kafka):
    """Every record on the topic with the given key (payment id), in order."""

    def read(payment_id: str) -> list[dict]:
        consumer = Consumer(
            {
                "bootstrap.servers": kafka.get_bootstrap_server(),
                "group.id": f"test-{uuid.uuid4().hex}",
                "enable.auto.commit": False,
            }
        )
        try:
            partitions = consumer.list_topics(TOPIC, timeout=10).topics[TOPIC].partitions
            ends = {}
            for p in partitions:
                low, high = consumer.get_watermark_offsets(TopicPartition(TOPIC, p), timeout=10)
                if high > low:
                    ends[p] = high
            consumer.assign([TopicPartition(TOPIC, p, OFFSET_BEGINNING) for p in ends])
            events = []
            deadline = time.monotonic() + 30
            while ends:
                assert time.monotonic() < deadline, "timed out reading the topic"
                msg = consumer.poll(0.5)
                if msg is None or msg.error():
                    continue
                if msg.key() == payment_id.encode():
                    events.append(json.loads(msg.value()))
                if msg.offset() + 1 >= ends.get(msg.partition(), 0):
                    ends.pop(msg.partition(), None)
            return events
        finally:
            consumer.close()

    return read


def decide(risk, n: int = 1) -> tuple[str, list[str]]:
    """Makes n decisions for one payment through the API: its id, and the attempt ids."""
    payment_id = str(uuid.uuid4())
    bodies = [attempt(payment_id=payment_id, attempt_number=i + 1) for i in range(n)]
    for body in bodies:
        assert risk.decide(body).status_code == 200
    return payment_id, [b["attempt_id"] for b in bodies]


def attempts(events: list[dict]) -> list[str]:
    return [e["payload"]["attempt_id"] for e in events]


def unpublished(conn) -> int:
    return conn.execute("SELECT count(*) FROM outbox WHERE published_at IS NULL").fetchone()[0]


def end_lock_session(superuser) -> None:
    ended = superuser.execute(
        "SELECT pg_terminate_backend(pid, 5000) FROM pg_stat_activity WHERE application_name = %s",
        (LOCK_CONNECTION_NAME,),
    ).fetchall()
    assert ended == [(True,)]


def test_a_decision_arrives_in_its_envelope(risk, relay, published, kafka, superuser):
    payment_id, [attempt_id] = decide(risk)  # logged before the relay ever ran

    assert relay.publish_all() == 1

    [event] = published(payment_id)
    row = superuser.execute("SELECT event_id, occurred_at FROM outbox").fetchone()
    assert event["event_id"] == str(row[0])
    assert event["occurred_at"].endswith("Z")
    payload = event.pop("payload")
    EVENT_SCHEMA.validate(payload)
    assert payload["attempt_id"] == attempt_id
    assert {k: v for k, v in event.items() if k not in ("event_id", "occurred_at")} == {
        "type": "risk.decision",
        "schema_version": 1,
        "aggregate_type": "payment",
        "aggregate_id": payment_id,
        "aggregate_version": 1,
        "traceparent": None,
    }
    assert relay.publish_all() == 0  # marked, so not sent again
    admin = AdminClient({"bootstrap.servers": kafka.get_bootstrap_server()})
    assert len(admin.list_topics(TOPIC, timeout=10).topics[TOPIC].partitions) == 6


def test_one_payments_decisions_arrive_in_version_order(risk, relay_settings, published):
    payment_id, attempt_ids = decide(risk, 5)

    with closing(Relay(replace(relay_settings, batch_size=2))) as relay:
        assert relay.publish_all() == 5

    events = published(payment_id)
    assert attempts(events) == attempt_ids
    assert [e["aggregate_version"] for e in events] == [1, 2, 3, 4, 5]


def test_a_relay_that_dies_before_marking_is_followed_by_one_that_sends_the_same_events(
    risk, relay_settings, published, superuser
):
    payment_id, attempt_ids = decide(risk, 3)

    class Crash(Exception):
        pass

    def crash():
        raise Crash

    with closing(Relay(relay_settings, before_mark=crash)) as dying, pytest.raises(Crash):
        dying.publish_all()
    assert unpublished(superuser) == 3
    with closing(Relay(relay_settings)) as successor:
        assert successor.publish_all() == 3

    events = published(payment_id)
    assert attempts(events) == attempt_ids * 2
    assert [e["event_id"] for e in events[:3]] == [e["event_id"] for e in events[3:]]


def test_while_kafka_is_down_decisions_commit_and_wait(
    risk, relay_settings, kafka, published, superuser
):
    container = kafka.get_wrapped_container()
    with closing(Relay(replace(relay_settings, send_timeout_seconds=2))) as relay:
        relay.publish_all()  # connected, and the topic exists
        container.pause()
        try:
            payment_id, attempt_ids = decide(risk, 2)
            with pytest.raises(KafkaException):
                relay.publish_all()
            assert unpublished(superuser) == 2
        finally:
            container.unpause()

        deadline = time.monotonic() + 45
        while unpublished(superuser):
            assert time.monotonic() < deadline, "the relay never caught up"
            try:
                relay.publish_all()
            except KafkaException:
                time.sleep(0.5)

    # At least once: the paused broker may also have taken the first try.
    assert list(dict.fromkeys(attempts(published(payment_id)))) == attempt_ids


def test_a_standby_publishes_nothing_until_the_active_relay_loses_its_lock(
    risk, relay, relay_settings, published, superuser
):
    relay.publish_all()  # takes the lock
    payment_id, attempt_ids = decide(risk)
    with closing(Relay(relay_settings)) as standby:
        assert standby.publish_all() == 0
        assert unpublished(superuser) == 1

        superuser.execute(
            "SELECT pg_terminate_backend(pid, 5000) FROM pg_stat_activity JOIN pg_locks"
            " USING (pid) WHERE locktype = 'advisory' AND application_name = %s",
            (LOCK_CONNECTION_NAME,),
        )
        assert standby.publish_all() == 1
        assert relay.publish_all() == 0  # now the standby
    assert attempts(published(payment_id)) == attempt_ids


def test_a_relay_taking_over_waits_for_the_batch_still_in_flight(
    risk, relay_settings, published, superuser
):
    payment_id, attempt_ids = decide(risk, 2)
    counts = []
    with closing(Relay(relay_settings)) as successor:
        takeover = threading.Thread(target=lambda: counts.append(successor.publish_all()))

        def lose_the_lock_mid_batch():
            end_lock_session(superuser)
            takeover.start()
            takeover.join(1.5)
            assert takeover.is_alive(), "the successor did not wait for the batch"

        with closing(Relay(relay_settings, before_mark=lose_the_lock_mid_batch)) as first:
            assert first.publish_all() == 2
            takeover.join(30)
    assert counts == [0]
    assert attempts(published(payment_id)) == attempt_ids


def test_a_batch_whose_relay_lost_the_lock_sends_nothing(risk, relay, superuser):
    relay.publish_all()
    decide(risk)
    end_lock_session(superuser)
    assert relay._publish_batch() == 0  # between losing the lock and the next check of it
    assert unpublished(superuser) == 1
    assert relay.publish_all() == 1  # takes the lock again


def test_the_running_relay_recovers_from_a_lost_database_session(risk, relay, published, superuser):
    stop = threading.Event()
    thread = threading.Thread(target=relay.run, args=(stop,))
    thread.start()
    try:
        decide(risk)
        _wait(lambda: unpublished(superuser) == 0)
        superuser.execute(
            "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = 'risk_relay'"
        )
        payment_id, attempt_ids = decide(risk)
        _wait(lambda: unpublished(superuser) == 0)
    finally:
        stop.set()
        thread.join(30)
    assert not thread.is_alive()
    assert attempts(published(payment_id)) == attempt_ids


def _wait(check, timeout=30.0):
    deadline = time.monotonic() + timeout
    while not check():
        assert time.monotonic() < deadline, "timed out waiting for the relay"
        time.sleep(0.1)


def test_the_purge_deletes_only_rows_published_longer_ago_than_its_age(
    risk, relay_settings, superuser
):
    _, attempt_ids = decide(risk, 5)
    ids = [i for (i,) in superuser.execute("SELECT id FROM outbox ORDER BY id")]
    for row_id, published_at in zip(ids, ["8 days", "9 days", "10 days", "6 days"], strict=False):
        superuser.execute(
            "UPDATE outbox SET published_at = now() - %s::interval WHERE id = %s",
            (published_at, row_id),
        )
    superuser.execute(  # the last is unpublished, and older than any
        "UPDATE outbox SET created_at = now() - interval '30 days' WHERE id = %s", (ids[4],)
    )

    with closing(Relay(replace(relay_settings, purge_batch_size=2))) as relay:
        assert relay.purge() == 3

    assert [i for (i,) in superuser.execute("SELECT id FROM outbox ORDER BY id")] == ids[3:]


def test_metrics_report_the_oldest_unpublished_rows_age(risk, relay, superuser):
    assert scrape(risk)[AGE] == 0
    decide(risk, 2)
    superuser.execute(
        "UPDATE outbox SET created_at = now() - interval '90 seconds'"
        " WHERE id = (SELECT min(id) FROM outbox)"
    )
    assert 90 <= scrape(risk)[AGE] < 120

    relay.publish_all()
    assert scrape(risk)[AGE] == 0


@pytest.mark.parametrize(
    ("role", "statement"),
    [
        ("risk_relay", "SELECT 1 FROM decision"),
        ("risk_relay", "INSERT INTO outbox_aggregate VALUES ('payment', 'p', 1)"),
        ("risk_relay", "UPDATE outbox SET payload = '{}'"),
        ("risk_relay", "INSERT INTO outbox (topic) VALUES ('t')"),
        ("risk_app", "UPDATE outbox SET published_at = now()"),
        ("risk_app", "DELETE FROM outbox"),
    ],
)
def test_each_role_may_do_only_its_part(migrated, role, statement):
    with (
        psycopg.connect(_dsn(migrated, role), autocommit=True) as conn,
        pytest.raises(psycopg.errors.InsufficientPrivilege),
    ):
        conn.execute(statement)
