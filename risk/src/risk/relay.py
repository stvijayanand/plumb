"""The outbox relay (ADR 0009, #171): a separate process, from the risk image, that copies
unpublished outbox rows to Kafka in id order, each to its topic, keyed by its aggregate id,
carrying the whole envelope. It follows the orchestrator's relay (plumb.outbox.OutboxRelay)
in how it orders, locks and recovers.

Each batch is one transaction: lock the oldest unpublished rows, send them, wait for every
acknowledgement, and only then mark them published. If any send fails the batch rolls back
and is sent again on a later poll, so delivery is at least once. It selects rows not yet
published, never rows past a high-water mark, so a row that commits late is still sent.

One relay is active at a time, which keeps each key's events in version order. A relay polls
only while it holds the session advisory lock LOCK_KEY, on a connection of its own; any other
is a standby. A batch can still be in flight when its relay loses that lock, so every batch
first takes the transaction lock BATCH_LOCK_KEY, waiting for another relay's batch to end,
and only then checks that its own relay still holds LOCK_KEY."""

import json
import logging
import threading
import time
from collections.abc import Callable
from datetime import UTC, datetime

import psycopg
from confluent_kafka import KafkaError, KafkaException, Producer
from confluent_kafka.admin import AdminClient, NewTopic
from psycopg.rows import dict_row

from risk.config import RelaySettings

logger = logging.getLogger("risk.relay")

# "plumb" in ASCII, then ADR 0009's number: the Java relay's key too. Advisory locks are per
# database, so the two never meet.
LOCK_KEY = 0x706C756D62000009
BATCH_LOCK_KEY = LOCK_KEY + 1
LOCK_CONNECTION_NAME = "plumb-outbox-relay-lock"

PURGE_INTERVAL_SECONDS = 3600


def envelope(row: dict) -> bytes:
    """The record's value: ADR 0009's envelope, as JSON."""
    return json.dumps(
        {
            "event_id": str(row["event_id"]),
            "type": row["type"],
            "schema_version": row["schema_version"],
            "aggregate_type": row["aggregate_type"],
            "aggregate_id": row["aggregate_id"],
            "aggregate_version": row["aggregate_version"],
            "occurred_at": _utc(row["occurred_at"]),
            "traceparent": row["traceparent"],
            "payload": row["payload"],
        }
    ).encode()


def _utc(at: datetime) -> str:
    return at.astimezone(UTC).isoformat().replace("+00:00", "Z")


class Relay:
    def __init__(self, settings: RelaySettings, *, before_mark: Callable[[], None] = lambda: None):
        """`before_mark` runs after Kafka acknowledged a batch and before it is marked, so a
        test can stop the relay there, as a crash would."""
        self._settings = settings
        self._before_mark = before_mark
        self._work: psycopg.Connection | None = None
        self._lock: psycopg.Connection | None = None
        self._lock_session: tuple[int, datetime] | None = None
        self._producer: Producer | None = None
        self._topics_created = False

    def run(self, stop: threading.Event) -> None:
        """Publishes and purges until `stop` is set. A failure is logged and tried again: rows
        wait in Postgres meanwhile."""
        purge_at = time.monotonic()
        while not stop.is_set():
            try:
                self.publish_all()
                if time.monotonic() >= purge_at:
                    self.purge()
                    purge_at = time.monotonic() + PURGE_INTERVAL_SECONDS
            except (psycopg.Error, KafkaException):
                logger.exception("relay run failed; trying again")
            stop.wait(self._settings.poll_interval_seconds)

    def publish_all(self) -> int:
        """Publishes every row that is unpublished and committed, a batch per transaction: how
        many. A standby publishes nothing. Raises if a batch fails, having rolled it back."""
        try:
            if not self._holds_lock():
                return 0
            self._create_topics()
            total = 0
            while True:
                published = self._publish_batch()
                total += published
                if published < self._settings.batch_size:
                    return total
        except psycopg.Error:
            self._close_work()
            raise

    def purge(self) -> int:
        """Deletes every row published longer ago than the purge age, oldest first, in batches:
        how many. Never an unpublished row, however old."""
        total = 0
        try:
            while True:
                deleted = (
                    self._connection()
                    .execute(
                        "DELETE FROM outbox WHERE id IN (SELECT id FROM outbox"
                        " WHERE published_at < clock_timestamp() - make_interval(secs => %s)"
                        " ORDER BY published_at LIMIT %s)",
                        (self._settings.purge_age_seconds, self._settings.purge_batch_size),
                    )
                    .rowcount
                )
                total += deleted
                if deleted < self._settings.purge_batch_size:
                    return total
        except psycopg.Error:
            self._close_work()
            raise

    def close(self) -> None:
        self._close_lock()
        self._close_work()
        self._discard_producer()

    def _publish_batch(self) -> int:
        conn = self._connection()
        with conn.transaction():
            if not self._still_holds_lock(conn):
                return 0
            rows = (
                conn.cursor(row_factory=dict_row)
                .execute(
                    "SELECT id, event_id, topic, type, schema_version, aggregate_type,"
                    " aggregate_id, aggregate_version, occurred_at, traceparent, payload"
                    " FROM outbox WHERE published_at IS NULL ORDER BY id LIMIT %s"
                    " FOR UPDATE SKIP LOCKED",
                    (self._settings.batch_size,),
                )
                .fetchall()
            )
            if not rows:
                return 0
            self._send(rows)
            self._before_mark()
            conn.execute(
                "UPDATE outbox SET published_at = clock_timestamp() WHERE id = ANY(%s)",
                ([row["id"] for row in rows],),
            )
            return len(rows)

    def _send(self, rows: list[dict]) -> None:
        """Sends the rows in order and waits for every acknowledgement. After a failure the
        producer is discarded with whatever it still holds, so nothing from a rolled-back batch
        can be sent after the batch that replaces it."""
        errors: list[KafkaError] = []

        def acknowledged(error, _message):
            if error is not None:
                errors.append(error)

        if self._producer is None:
            self._producer = Producer(self._producer_config())
        try:
            for row in rows:
                self._producer.produce(
                    row["topic"],
                    key=row["aggregate_id"].encode(),
                    value=envelope(row),
                    on_delivery=acknowledged,
                )
            # Each message fails by itself at the send timeout; the margin lets it say so.
            waiting = self._producer.flush(self._settings.send_timeout_seconds + 5)
            if errors:
                raise KafkaException(errors[0])
            if waiting:
                raise KafkaException(KafkaError(KafkaError._TIMED_OUT))
        except BaseException:
            self._discard_producer()
            raise

    def _producer_config(self) -> dict:
        return {
            "bootstrap.servers": self._settings.kafka_bootstrap_servers,
            "client.id": "plumb-risk-outbox-relay",
            "enable.idempotence": True,
            "acks": "all",
            "message.timeout.ms": int(self._settings.send_timeout_seconds * 1000),
        }

    def _discard_producer(self) -> None:
        if self._producer is not None:
            self._producer.purge()
            self._producer.flush(1)
            self._producer = None

    def _create_topics(self) -> None:
        """Creates the configured topics that are missing, once."""
        if self._topics_created:
            return
        s = self._settings
        admin = AdminClient({"bootstrap.servers": s.kafka_bootstrap_servers})
        topics = [NewTopic(t, num_partitions=s.partitions) for t in s.topics]
        created = admin.create_topics(topics, request_timeout=s.send_timeout_seconds)
        for future in created.values():
            try:
                future.result()
            except KafkaException as e:
                if e.args[0].code() != KafkaError.TOPIC_ALREADY_EXISTS:
                    raise
        self._topics_created = True

    def _holds_lock(self) -> bool:
        """Whether this relay holds LOCK_KEY, taking it if it is free. The lock lasts as long as
        its session, so a live connection that took it still holds it."""
        if self._lock is not None:
            try:
                self._lock.execute("SELECT 1")
            except psycopg.Error:
                logger.warning("lost the relay's lock connection")
                self._close_lock()
        try:
            if self._lock is None:
                self._lock = self._connect(application_name=LOCK_CONNECTION_NAME)
            if self._lock_session is None:
                locked, pid, started = self._lock.execute(
                    "SELECT pg_try_advisory_lock(%s), pid, backend_start"
                    " FROM pg_stat_activity WHERE pid = pg_backend_pid()",
                    (LOCK_KEY,),
                ).fetchone()
                self._lock_session = (pid, started) if locked else None
                if locked:
                    logger.info("this relay is active")
        except psycopg.Error:
            self._close_lock()
            raise
        return self._lock_session is not None

    def _still_holds_lock(self, conn: psycopg.Connection) -> bool:
        """In a batch's transaction: waits for any other relay's batch to end, and only then
        checks this relay's lock. Its session is known by pid and start, as pids are reused."""
        conn.execute("SELECT pg_advisory_xact_lock(%s)", (BATCH_LOCK_KEY,))
        pid, started = self._lock_session
        (held,) = conn.execute(
            "SELECT EXISTS (SELECT 1 FROM pg_locks JOIN pg_stat_activity USING (pid)"
            " WHERE locktype = 'advisory' AND classid::bigint = %s AND objid::bigint = %s"
            " AND objsubid = 1 AND granted AND pid = %s AND backend_start = %s)",
            (LOCK_KEY >> 32, LOCK_KEY & 0xFFFFFFFF, pid, started),
        ).fetchone()
        return held

    def _connect(self, **kwargs) -> psycopg.Connection:
        return psycopg.connect(
            self._settings.database_url, autocommit=True, connect_timeout=5, **kwargs
        )

    def _connection(self) -> psycopg.Connection:
        if self._work is None or self._work.closed:
            self._work = self._connect()
        return self._work

    def _close_work(self) -> None:
        if self._work is not None:
            self._work.close()
            self._work = None

    def _close_lock(self) -> None:
        self._lock_session = None
        if self._lock is not None:
            self._lock.close()
            self._lock = None


async def oldest_unpublished_age(conn: psycopg.AsyncConnection) -> float:
    """The age in seconds of the oldest row not yet published, 0 if there is none, on
    Postgres's clock."""
    cursor = await conn.execute(
        "SELECT COALESCE(EXTRACT(EPOCH FROM clock_timestamp() - min(created_at)), 0)"
        " FROM outbox WHERE published_at IS NULL"
    )
    return float((await cursor.fetchone())[0])
