"""The shadow scorer (#174): a separate process, from the risk image, in a Kafka consumer
group of its own on `risk.decisions`. For each live decision it runs the configured challenger
on the snapshot the decision log holds, and logs a shadow decision, never enforced, with its
outbox row. Behind the relay, it always runs after the live reply (ADR 0010), and outside the
decision service, so a slow or broken challenger can't touch the auth path.

ADR 0009, an aggregating consumer: at least once, deduped by UNIQUE (attempt_id, challenger),
parked in `shadow_dead_letter` on a persistent failure. A challenger that doesn't load fails
every event, and one that hangs is given up on after a timeout, so its events are all parked
under its name; `redrive`, run with that challenger
configured, scores them once it is fixed."""

import asyncio
import functools
import json
import logging
import threading
import time
import uuid
from concurrent.futures import Future
from datetime import UTC, datetime

import psycopg
from confluent_kafka import Consumer, KafkaError

from risk import challenger, log, models, parking
from risk.config import ShadowSettings

logger = logging.getLogger("risk.shadow")

DEAD_LETTER = "shadow_dead_letter"


def live_attempt(value: bytes) -> str | None:
    """The attempt of a live decision's event, or None for any other: a shadow decision is
    never scored. Raises on a message that is not a well-formed event: the caller parks it."""
    envelope = json.loads(value)
    if envelope["type"] != "risk.decision":
        return None
    payload = envelope["payload"]
    if payload.get("role", "live") != "live":
        return None
    return str(uuid.UUID(payload["attempt_id"]))


class EventScorer:
    """Scores one event at a time. The model is loaded on first use and kept, so a model
    that doesn't load fails the event, not the process."""

    def __init__(self, settings: ShadowSettings):
        self._settings = settings
        self._event_schema = log.event_validator(settings.event_schema_dir)
        self._model: models.Model | None = None
        self.challenger = challenger.name(settings.rule_set, settings.model)
        self._scoring: Future | None = None

    async def apply(self, conn: psycopg.AsyncConnection, value: bytes) -> bool:
        """Logs the shadow decision for one message; False if it called for none or the
        attempt already has this challenger's."""
        attempt_id = live_attempt(value)
        if attempt_id is None:
            return False
        entry = await log.find(conn, attempt_id)
        if entry is None:
            raise LookupError(f"no logged decision for attempt {attempt_id}")
        started = time.perf_counter()
        outcome = await self._decide(entry["snapshot"])
        duration_ms = (time.perf_counter() - started) * 1000
        return await log.record_shadow(
            conn,
            entry=entry,
            challenger=self.challenger,
            rule_set=self._settings.rule_set,
            model_version=self._settings.model,
            outcome=outcome,
            scored_at=datetime.now(UTC),
            duration_ms=duration_ms,
            event_schema=self._event_schema,
        )

    async def _decide(self, snapshot: dict) -> challenger.Outcome:
        """The challenger's outcome, or TimeoutError. It runs in a thread of its own, which
        can't be stopped, only given up on: until it returns, every further event fails at
        once, so a hung challenger holds one thread, not one for each event."""
        if self._scoring is not None and not self._scoring.done():
            raise TimeoutError(f"{self.challenger} is still scoring an earlier event")
        scoring = self._scoring = Future()
        scoring.set_running_or_notify_cancel()  # so that giving up doesn't cancel it

        def score() -> None:
            try:
                if self._settings.model and self._model is None:
                    self._model = models.load(self._settings.model)
                outcome = challenger.decide(self._settings.rule_set, self._model, snapshot)
            except BaseException as e:  # noqa: BLE001 - handed to the waiter
                scoring.set_exception(e)
            else:
                scoring.set_result(outcome)

        # A daemon, so that a hung one doesn't keep the process from exiting.
        threading.Thread(target=score, name="challenger", daemon=True).start()
        return await asyncio.wait_for(
            asyncio.wrap_future(scoring), self._settings.score_timeout_seconds
        )


class ShadowScorer:
    def __init__(
        self, settings: ShadowSettings, *, max_attempts: int = 3, backoff_seconds: float = 0.5
    ):
        self._settings = settings
        self._max_attempts = max_attempts
        self._backoff = backoff_seconds

    def run(self, stop: threading.Event | None = None) -> None:
        """Consumes until `stop` is set (forever, if it is None)."""
        asyncio.run(self._run(stop or threading.Event()))

    async def _run(self, stop: threading.Event) -> None:
        s = self._settings
        scorer = EventScorer(s)
        consumer = Consumer(
            {
                "bootstrap.servers": s.kafka_bootstrap_servers,
                "group.id": s.consumer_group,
                "enable.auto.commit": False,
                "auto.offset.reset": "earliest",
            }
        )
        conn = None
        try:
            consumer.subscribe([s.topic])
            logger.info("scoring live decisions with %s", scorer.challenger)
            while not stop.is_set():
                msg = await asyncio.to_thread(consumer.poll, 0.2)
                if msg is None:
                    continue
                if msg.error():
                    if msg.error().code() != KafkaError._PARTITION_EOF:
                        logger.error("kafka: %s", msg.error())
                    continue
                if conn is None or conn.closed:
                    conn = await _connect(s)
                await parking.handle(
                    conn,
                    msg,
                    functools.partial(scorer.apply, conn),
                    table=DEAD_LETTER,
                    labels={"challenger": scorer.challenger},
                    max_attempts=self._max_attempts,
                    backoff_seconds=self._backoff,
                    logger=logger,
                )
                await asyncio.to_thread(consumer.commit, message=msg, asynchronous=False)
        finally:
            consumer.close()
            if conn is not None:
                await conn.close()


async def _connect(settings: ShadowSettings) -> psycopg.AsyncConnection:
    return await psycopg.AsyncConnection.connect(
        settings.database_url, autocommit=True, connect_timeout=5
    )


async def redrive(settings: ShadowSettings) -> tuple[int, int]:
    """Scores again every event the configured challenger parked. Returns how many it logged a
    shadow decision for and how many events are still parked, any challenger's."""
    scorer = EventScorer(settings)
    async with await _connect(settings) as conn:
        applied, still_parked = await parking.redrive(
            conn,
            functools.partial(scorer.apply, conn),
            table=DEAD_LETTER,
            labels={"challenger": scorer.challenger},
            logger=logger,
        )
        others = await (
            await conn.execute(
                f"SELECT challenger, count(*) FROM {DEAD_LETTER}"
                " WHERE redriven_at IS NULL AND challenger <> %s GROUP BY challenger",
                (scorer.challenger,),
            )
        ).fetchall()
    for name, events in others:
        logger.warning("%s event(s) parked by %s: redrive with it configured", events, name)
    return applied, still_parked
