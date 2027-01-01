import asyncio
import json
import logging
import time
import uuid
from collections.abc import Callable
from contextlib import asynccontextmanager
from datetime import UTC, datetime

import jsonschema
import psycopg
from confluent_kafka import KafkaException
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, Response
from psycopg_pool import AsyncConnectionPool
from redis import RedisError
from redis.asyncio import Redis

from risk import consumer, log, parking, relay, replay, rule_sets, shadow
from risk.config import Settings
from risk.history import History
from risk.metrics import FeaturesHealth, Metrics, OutboxHealth, ShadowHealth
from risk.migrate import migrate
from risk.velocity import Velocity

logger = logging.getLogger("risk")

UNAVAILABLE = (psycopg.OperationalError, psycopg.InterfaceError, TimeoutError, RedisError)


def _validator(settings: Settings, name: str) -> jsonschema.Draft202012Validator:
    schema = json.loads((settings.schema_dir / name).read_text())
    return jsonschema.Draft202012Validator(schema, format_checker=jsonschema.FormatChecker())


def create_app(
    settings: Settings, now: Callable[[], datetime] = lambda: datetime.now(UTC)
) -> FastAPI:
    metrics = Metrics()
    request_schema = _validator(settings, "decision.request.v1.schema.json")
    event_schema = log.event_validator(settings.event_schema_dir)

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        if settings.migrator_database_url:
            await asyncio.to_thread(migrate, settings.migrator_database_url)
        # open without waiting: the service starts even if Postgres is down, and
        # then answers 503 / not ready until it is back.
        pool = AsyncConnectionPool(
            settings.database_url,
            min_size=1,
            max_size=10,
            timeout=settings.db_timeout_seconds,
            open=False,
            check=AsyncConnectionPool.check_connection,
            kwargs={"connect_timeout": max(1, int(settings.db_timeout_seconds))},
        )
        await pool.open(wait=False)
        app.state.pool = pool
        redis = Redis.from_url(
            settings.redis_url,
            socket_timeout=settings.redis_timeout_seconds,
            socket_connect_timeout=settings.redis_timeout_seconds,
        )
        app.state.velocity = Velocity(redis, now)
        app.state.history = History(redis)
        # Only to read the consumer's lag for /metrics; decisions do not use Kafka.
        kafka = consumer.lag_reader(settings) if settings.kafka_bootstrap_servers else None
        app.state.kafka = kafka
        try:
            yield
        finally:
            if kafka:
                kafka.close()
            await redis.aclose()
            await pool.close()

    app = FastAPI(title="Plumb risk decision service", lifespan=lifespan)

    def unavailable(what: str) -> JSONResponse:
        return JSONResponse({"detail": f"{what} unavailable"}, status_code=503)

    async def bounded(coro):
        return await asyncio.wait_for(coro, settings.db_timeout_seconds)

    @app.get("/health")
    async def health(request: Request):
        async def ping():
            async with request.app.state.pool.connection() as conn:
                await conn.execute("SELECT 1")

        try:
            await bounded(ping())
            await bounded(request.app.state.velocity.ping())
        except UNAVAILABLE:
            return JSONResponse({"status": "not_ready"}, status_code=503)
        return {"status": "ready"}

    async def logged_decision(request: Request, attempt_id: str) -> dict | None:
        async with request.app.state.pool.connection() as conn:
            return await log.find(conn, attempt_id)

    async def parked_events(request: Request, table: str) -> int | None:
        async def count():
            async with request.app.state.pool.connection() as conn:
                return await parking.parked_count(conn, table)

        try:
            return await bounded(count())
        except (psycopg.Error, TimeoutError):
            logger.warning("parked events unknown: %s unavailable", table, exc_info=True)
            return None

    async def outbox_age(request: Request) -> float | None:
        async def age():
            async with request.app.state.pool.connection() as conn:
                return await relay.oldest_unpublished_age(conn)

        try:
            return await bounded(age())
        except (psycopg.Error, TimeoutError):
            logger.warning("outbox age unknown: outbox unavailable", exc_info=True)
            return None

    async def consumer_lag(request: Request) -> dict[int, int] | None:
        if request.app.state.kafka is None:
            return None
        try:
            return await asyncio.to_thread(
                consumer.lag,
                request.app.state.kafka,
                settings.payments_topic,
                settings.kafka_timeout_seconds,
            )
        except KafkaException as e:
            logger.warning("consumer lag unknown: %s", e)
            return None

    @app.get("/metrics")
    async def scrape(request: Request):
        lag, parked, shadow_parked, age = await asyncio.gather(
            consumer_lag(request),
            parked_events(request, consumer.DEAD_LETTER),
            parked_events(request, shadow.DEAD_LETTER),
            outbox_age(request),
        )
        body = metrics.exposition(
            FeaturesHealth(lag=lag, parked=parked),
            ShadowHealth(shadow_parked),
            OutboxHealth(age),
        )
        return Response(body, media_type="text/plain; version=0.0.4")

    @app.post("/v1/decisions")
    async def decide(request: Request):
        started = time.perf_counter()
        response = await decision(request, started)
        if isinstance(response, dict):  # a decision; error replies are JSONResponses
            metrics.decision_duration.observe(time.perf_counter() - started)
        return response

    async def decision(request: Request, started: float):
        try:
            body = json.loads(await request.body())
        except ValueError:
            return JSONResponse({"detail": "body is not JSON"}, status_code=422)
        errors = sorted(request_schema.iter_errors(body), key=lambda e: list(e.path))
        if errors:
            detail = [{"path": list(e.absolute_path), "message": e.message} for e in errors]
            return JSONResponse({"detail": detail}, status_code=422)

        try:
            existing = await bounded(logged_decision(request, body["attempt_id"]))
            if existing is None:
                # Counted before the rules read: the attempt is in its own counts.
                counts = await bounded(request.app.state.velocity.count(body))
                history = await bounded(request.app.state.history.read(body))
                snapshot = {
                    "request": body,
                    "evaluated_at": now().isoformat(),
                    "velocity": counts.as_features(),
                    "activity": counts.activity,
                    "history": history,
                }
                outcome = rule_sets.evaluate(settings.rule_set, snapshot)
                decided_at = now()
                duration_ms = (time.perf_counter() - started) * 1000

                async def write() -> dict | None:
                    async with request.app.state.pool.connection() as conn:
                        written = await log.record(
                            conn,
                            request=body,
                            snapshot=snapshot,
                            rule_set=settings.rule_set,
                            decision=outcome.decision,
                            reason_codes=outcome.reason_codes,
                            rule_results=[r.as_json() for r in outcome.results],
                            decided_at=decided_at,
                            duration_ms=duration_ms,
                            event_schema=event_schema,
                        )
                        # Lost a race on UNIQUE (attempt_id): answer with the winner's.
                        return None if written else await log.find(conn, body["attempt_id"])

                existing = await bounded(write())
                if existing is None:
                    metrics.decided(outcome.decision, outcome.reason_codes)
                    return _reply_from(
                        body["attempt_id"],
                        outcome.decision,
                        settings.rule_set,
                        outcome.reason_codes,
                        decided_at,
                    )
        except UNAVAILABLE:
            logger.exception("decision log unavailable")
            return unavailable("decision log")

        if existing["request"] != body:
            logger.warning(
                "attempt %s asked again with a different body; returning the logged decision",
                body["attempt_id"],
            )
        return _reply_from(
            existing["attempt_id"],
            existing["decision"],
            existing["rule_set"],
            existing["reason_codes"],
            datetime.fromisoformat(existing["decided_at"]),
        )

    @app.get("/v1/decisions/{attempt_id}")
    async def get_decision(attempt_id: str, request: Request):
        try:
            uuid.UUID(attempt_id)
        except ValueError:
            return JSONResponse({"detail": "not a valid attempt id"}, status_code=404)
        try:
            entry = await bounded(logged_decision(request, attempt_id))
        except UNAVAILABLE:
            return unavailable("decision log")
        if entry is None:
            return JSONResponse({"detail": "no decision logged for this attempt"}, status_code=404)
        return entry

    @app.post("/v1/decisions/{attempt_id}/replay")
    async def replay_decision(attempt_id: str, request: Request):
        try:
            uuid.UUID(attempt_id)
        except ValueError:
            return JSONResponse({"detail": "not a valid attempt id"}, status_code=404)
        try:
            entry = await bounded(logged_decision(request, attempt_id))
        except UNAVAILABLE:
            return unavailable("decision log")
        if entry is None:
            return JSONResponse({"detail": "no decision logged for this attempt"}, status_code=404)
        try:
            return replay.replay_entry(entry)
        except rule_sets.UnknownRuleSet:
            return JSONResponse(
                {"detail": f"this build has no rule set {entry['rule_set']}"}, status_code=409
            )

    return app


def _reply_from(attempt_id, decision, rule_set, reason_codes, decided_at: datetime) -> dict:
    return {
        "attempt_id": str(attempt_id),
        "decision": decision,
        "rule_set": rule_set,
        "reason_codes": list(reason_codes),
        "decided_at": decided_at.astimezone(UTC).isoformat(),
    }
