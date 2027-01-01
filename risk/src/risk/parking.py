"""Park and redrive (ADR 0009), for the consumers that aggregate: an event that keeps failing
is set aside in the consumer's dead-letter table and the consumer carries on; redrive applies
the parked events again once the cause is fixed. `table` is always a constant of ours."""

import asyncio
import json
import logging
from collections.abc import Awaitable, Callable

import psycopg

# Applies one message's value; True if it changed anything.
Apply = Callable[[bytes], Awaitable[bool]]


async def handle(
    conn: psycopg.AsyncConnection,
    msg,
    apply: Apply,
    *,
    table: str,
    labels: dict[str, str] | None = None,
    max_attempts: int,
    backoff_seconds: float,
    logger: logging.Logger,
) -> None:
    """Applies a Kafka message, trying `max_attempts` times before parking it. `labels` are
    further columns of the parked row; their names are constants of ours too."""
    value = msg.value() or b""
    error: Exception | None = None
    for attempt in range(1, max_attempts + 1):
        try:
            await apply(value)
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
            if attempt < max_attempts:
                await asyncio.sleep(backoff_seconds * attempt)
    logger.error("parking event at %s/%s/%s: %r", msg.topic(), msg.partition(), msg.offset(), error)
    event_id = None
    try:
        event_id = str(json.loads(value)["event_id"])
    except Exception:  # noqa: BLE001 - a poison event may have no readable id
        pass
    row = (labels or {}) | {
        "topic": msg.topic(),
        "partition": msg.partition(),
        "kafka_offset": msg.offset(),
        "event_id": event_id,
        "value": value,
        "error": repr(error),
    }
    await conn.execute(
        f"INSERT INTO {table} ({', '.join(row)}) VALUES ({', '.join(['%s'] * len(row))})",
        list(row.values()),
    )


async def parked_count(conn: psycopg.AsyncConnection, table: str) -> int:
    """The parked events not yet redriven."""
    cursor = await conn.execute(f"SELECT count(*) FROM {table} WHERE redriven_at IS NULL")
    return (await cursor.fetchone())[0]


async def redrive(
    conn: psycopg.AsyncConnection,
    apply: Apply,
    *,
    table: str,
    labels: dict[str, str] | None = None,
    logger: logging.Logger,
) -> tuple[int, int]:
    """Applies every parked event again, oldest first, through the same path as the consumer,
    so a second redrive changes nothing. With `labels`, only the events parked under them are
    tried. Returns how many it applied and how many are still parked, tried or not."""
    applied = 0
    labels = labels or {}
    where = "".join(f" AND {column} = %s" for column in labels)
    rows = await (
        await conn.execute(
            f"SELECT id, value FROM {table} WHERE redriven_at IS NULL{where} ORDER BY id",
            list(labels.values()),
        )
    ).fetchall()
    for row_id, value in rows:
        try:
            applied += await apply(bytes(value))
        except Exception as e:  # noqa: BLE001
            logger.error("parked event %s still fails: %r", row_id, e)
            await conn.execute(f"UPDATE {table} SET error = %s WHERE id = %s", (repr(e), row_id))
            continue
        await conn.execute(f"UPDATE {table} SET redriven_at = now() WHERE id = %s", (row_id,))
    return applied, await parked_count(conn, table)
