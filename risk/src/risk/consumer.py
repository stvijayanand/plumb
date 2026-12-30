"""The features consumer: a separate process, from the risk image, in a Kafka consumer
group on `payments`. It teaches the payer's history (risk.history) from payments that
went through: a card payment *captured*, an ACH payment *succeeded*.

ADR 0009, an aggregating consumer: at least once, deduped through the inbox table
(UNIQUE (event_id)) in the same transaction as the Redis write, which is itself
idempotent per payment id. A persistent failure parks the event in `dead_letter` and the
consumer carries on; `redrive` applies the parked events once the cause is fixed.
Offsets are committed after the event is applied or parked.

Redis keeps nothing on disk. When the consumer starts and finds no history epoch there,
Redis was lost: it empties the inbox and reads the topic from its start, which rebuilds
the history from the last 30 days of events."""

import asyncio
import json
import logging
import threading
import time
from collections.abc import Callable

import psycopg
from confluent_kafka import (
    OFFSET_BEGINNING,
    Consumer,
    KafkaError,
    KafkaException,
    TopicPartition,
)
from psycopg_pool import AsyncConnectionPool
from redis.asyncio import Redis

from risk.config import Settings
from risk.history import History

logger = logging.getLogger("risk.consumer")

# What counts as a payment that went through, by method.
WENT_THROUGH = {"card": "captured", "ach": "succeeded"}


def facts_of(value: bytes) -> dict | None:
    """The history facts in a `payments` message, or None if it teaches nothing (another
    event type, or a payment that has not gone through). Raises on a message that is
    not a well-formed event: the caller parks it."""
    envelope = json.loads(value)
    if envelope["type"] != "payment.updated":
        return None
    payload = envelope["payload"]
    method = payload["method"]
    if WENT_THROUGH.get(method) != payload["transition"]["to"]:
        return None
    amount = payload["amount"]
    if isinstance(amount, bool) or not isinstance(amount, int) or amount <= 0:
        raise ValueError(f"amount is not a positive number of cents: {amount!r}")
    return {
        "event_id": envelope["event_id"],
        "payment_id": payload["payment_id"],
        "merchant_id": payload["merchant_id"],
        "payer_reference": (payload.get("payer") or {}).get("reference"),
        "fingerprint": (payload.get("payment_method") or {}).get("fingerprint"),
        "amount_cents": amount,
    }


async def apply(conn: psycopg.AsyncConnection, history: History, value: bytes) -> bool:
    """Applies one message; False if it taught nothing or had been applied already. The
    inbox row and the Redis write go together: a failed Redis write rolls the row back."""
    facts = facts_of(value)
    if facts is None:
        return False
    event_id = facts.pop("event_id")
    async with conn.transaction():
        cursor = await conn.execute(
            "INSERT INTO inbox (event_id) VALUES (%s) ON CONFLICT (event_id) DO NOTHING",
            (event_id,),
        )
        if cursor.rowcount == 0:
            return False
        await history.record(**facts)
    return True


class FeaturesConsumer:
    def __init__(
        self,
        settings: Settings,
        *,
        history: Callable[[Redis], History] = History,
        max_attempts: int = 3,
        backoff_seconds: float = 0.5,
    ):
        if not settings.kafka_bootstrap_servers:
            raise ValueError("RISK_KAFKA_BOOTSTRAP_SERVERS is not set")
        self._settings = settings
        self._history = history
        self._max_attempts = max_attempts
        self._backoff = backoff_seconds

    def run(self, stop: threading.Event | None = None) -> None:
        """Consumes until `stop` is set (forever, if it is None)."""
        asyncio.run(self._run(stop or threading.Event()))

    async def _run(self, stop: threading.Event) -> None:
        s = self._settings
        redis = Redis.from_url(
            s.redis_url,
            socket_timeout=s.redis_timeout_seconds,
            socket_connect_timeout=s.redis_timeout_seconds,
        )
        history = self._history(redis)
        pool = AsyncConnectionPool(s.database_url, min_size=1, max_size=2, open=False)
        await pool.open(wait=True, timeout=30)
        consumer = Consumer(
            {
                "bootstrap.servers": s.kafka_bootstrap_servers,
                "group.id": s.consumer_group,
                "enable.auto.commit": False,
                "auto.offset.reset": "earliest",
            }
        )
        try:
            rebuild = await History(redis).claim_epoch()
            if rebuild:
                logger.warning("no history in Redis: rebuilding it from the topic's start")
                async with pool.connection() as conn:
                    await conn.execute("DELETE FROM inbox")

            def on_assign(c, partitions):
                if rebuild:
                    for p in partitions:
                        p.offset = OFFSET_BEGINNING
                c.assign(partitions)

            consumer.subscribe([s.payments_topic], on_assign=on_assign)
            while not stop.is_set():
                msg = await asyncio.to_thread(consumer.poll, 0.2)
                if msg is None:
                    continue
                if msg.error():
                    if msg.error().code() != KafkaError._PARTITION_EOF:
                        logger.error("kafka: %s", msg.error())
                    continue
                async with pool.connection() as conn:
                    await self._handle(conn, history, msg)
                await asyncio.to_thread(consumer.commit, message=msg, asynchronous=False)
        finally:
            consumer.close()
            await pool.close()
            await redis.aclose()

    async def _handle(self, conn, history: History, msg) -> None:
        value = msg.value() or b""
        error: Exception | None = None
        for attempt in range(1, self._max_attempts + 1):
            try:
                await apply(conn, history, value)
                return
            except Exception as e:  # noqa: BLE001 - anything that persists is parked
                error = e
                logger.warning(
                    "event at %s/%s/%s failed (attempt %s): %r",
                    msg.topic(),
                    msg.partition(),
                    msg.offset(),
                    attempt,
                    e,
                )
                if attempt < self._max_attempts:
                    await asyncio.sleep(self._backoff * attempt)
        await park(conn, msg.topic(), msg.partition(), msg.offset(), value, error)


async def park(conn, topic: str, partition: int, offset: int, value: bytes, error) -> None:
    logger.error("parking event at %s/%s/%s: %r", topic, partition, offset, error)
    event_id = None
    try:
        event_id = str(json.loads(value)["event_id"])
    except Exception:  # noqa: BLE001 - a poison event may have no readable id
        pass
    await conn.execute(
        "INSERT INTO dead_letter (topic, partition, kafka_offset, event_id, value, error)"
        " VALUES (%s, %s, %s, %s, %s, %s)",
        (topic, partition, offset, event_id, value, repr(error)),
    )


async def parked_count(conn: psycopg.AsyncConnection) -> int:
    """The events in `dead_letter` not yet redriven."""
    cursor = await conn.execute("SELECT count(*) FROM dead_letter WHERE redriven_at IS NULL")
    return (await cursor.fetchone())[0]


def lag_reader(settings: Settings) -> Consumer:
    """A client that reads the consumer group's committed offsets. It never subscribes, so it
    does not join the group or take partitions from the consumer."""
    return Consumer(
        {
            "bootstrap.servers": settings.kafka_bootstrap_servers,
            "group.id": settings.consumer_group,
            "enable.auto.commit": False,
        }
    )


def lag(reader: Consumer, topic: str, timeout: float) -> dict[int, int]:
    """Events on `topic` the group has not committed, by partition; empty if the topic does
    not exist yet. Blocks for at most about `timeout` in all. Raises KafkaException if the
    broker does not answer in that time, or refuses."""
    deadline = time.monotonic() + timeout

    def remaining() -> float:
        left = deadline - time.monotonic()
        if left <= 0:
            raise KafkaException(KafkaError(KafkaError._TIMED_OUT))
        return left

    reader.poll(0)  # serves the client's queued error events, which would otherwise pile up
    metadata = reader.list_topics(topic, timeout=remaining()).topics[topic]
    if metadata.error:
        if metadata.error.code() == KafkaError.UNKNOWN_TOPIC_OR_PART:
            return {}
        raise KafkaException(metadata.error)
    asked = [TopicPartition(topic, p) for p in metadata.partitions]
    behind = {}
    for committed in reader.committed(asked, timeout=remaining()):
        if committed.error:
            raise KafkaException(committed.error)
        marks = reader.get_watermark_offsets(committed, timeout=remaining())
        if marks is None:
            raise KafkaException(KafkaError(KafkaError._TIMED_OUT))
        low, high = marks
        # Nothing committed (a negative offset) or committed offsets since expired: the
        # consumer starts from the earliest event kept (auto.offset.reset).
        behind[committed.partition] = high - max(committed.offset, low)
    return behind


async def redrive(
    settings: Settings, history: Callable[[Redis], History] = History
) -> tuple[int, int]:
    """Applies every parked event again, oldest first, through the same path as the
    consumer (inbox included, so a second redrive changes nothing). Returns how many it
    applied and how many are still parked."""
    redis = Redis.from_url(settings.redis_url, socket_timeout=settings.redis_timeout_seconds)
    history = history(redis)
    applied = still_parked = 0
    try:
        async with await psycopg.AsyncConnection.connect(
            settings.database_url, autocommit=True
        ) as conn:
            rows = await (
                await conn.execute(
                    "SELECT id, value FROM dead_letter WHERE redriven_at IS NULL ORDER BY id"
                )
            ).fetchall()
            for row_id, value in rows:
                try:
                    applied += await apply(conn, history, bytes(value))
                except Exception as e:  # noqa: BLE001
                    logger.error("parked event %s still fails: %r", row_id, e)
                    await conn.execute(
                        "UPDATE dead_letter SET error = %s WHERE id = %s", (repr(e), row_id)
                    )
                    still_parked += 1
                    continue
                await conn.execute(
                    "UPDATE dead_letter SET redriven_at = now() WHERE id = %s", (row_id,)
                )
    finally:
        await redis.aclose()
    return applied, still_parked
