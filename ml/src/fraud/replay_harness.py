"""Runs the held-out period through the risk service (#177):
`uv run python -m fraud.replay_harness`. Needs Docker.

The decision service decides every payment of the test period on an injected clock, so its
windows are measured in dataset time. The outbox relay and the shadow scorer run beside it as
their own processes, as in the Compose stack, against Postgres, Redis and Kafka of the run's
own. What champion and challenger decided is read back from the decision log, joined to the
dataset's labels and published as the shadow-vs-live report (fraud.shadow_report).

No orchestrator takes part, so the harness stands in for two things: it teaches each payer's
history as the features consumer would after a payment goes through (every transaction in the
dataset did), and it fills the histories from before the period the same way."""

import argparse
import asyncio
import contextlib
import itertools
import os
import subprocess
import sys
import tempfile
import time
from collections.abc import Iterator, Sequence
from contextvars import ContextVar
from dataclasses import asdict, dataclass
from datetime import datetime
from operator import attrgetter
from pathlib import Path

import httpx
import psycopg
import pyarrow as pa
import pyarrow.parquet as pq
from confluent_kafka.admin import AdminClient, NewTopic
from redis.asyncio import Redis
from risk.app import create_app
from risk.config import Settings
from risk.history import SAMPLE_SIZE, History
from risk.migrate import migrate
from risk.velocity import ACTIVITY_WINDOWS, Velocity
from testcontainers.community.kafka import KafkaContainer
from testcontainers.community.postgres import PostgresContainer
from testcontainers.community.redis import RedisContainer

from fraud import snapshots, sparkov
from fraud.cost_curve import CHAMPION, MODEL, RULES
from fraud.sparkov import Transaction
from fraud.training_set import DATA, SPLITS

REPO = Path(__file__).resolve().parents[3]
INIT_SQL = REPO / "infra" / "postgres" / "init" / "02-risk.sql"
HELD_OUT_FROM_MS = int(dict(SPLITS)["test"].timestamp() * 1000)
# The risk command, with the event loop psycopg needs on Windows.
RISK_COMMAND = (
    "import asyncio, sys\n"
    "if sys.platform == 'win32':\n"
    "    asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())\n"
    "from risk.cli import main\n"
    "sys.exit(main(sys.argv[1:]))\n"
)
PROGRESS_EVERY = 10_000
# How long the shadow scorer may log nothing before the run is given up on.
STALL_SECONDS = 300


@dataclass(frozen=True)
class Decided:
    """One held-out payment: what the log holds for it, and its label."""

    transaction_id: str
    decided_at: datetime
    amount_cents: int
    champion: str
    challenger: str
    score: float
    scoring_ms: float  # what the challenger took, as the shadow scorer measured it
    is_fraud: bool


def run(
    transactions: Sequence[Transaction],
    start_ms: int = HELD_OUT_FROM_MS,
    lanes: int = 8,
    scorers: int = 1,
) -> list[Decided]:
    """Replays every transaction from `start_ms` on. The earlier ones only fill the payers'
    histories. Payers share no state, so `lanes` of them are decided at once, each payer's
    transactions in time order. `scorers` shadow scorers share the topic's partitions."""
    ordered = sorted(transactions, key=attrgetter("at_ms", "id"))
    earlier = [t for t in ordered if t.at_ms < start_ms]
    held_out = [t for t in ordered if t.at_ms >= start_ms]
    factory = asyncio.SelectorEventLoop if sys.platform == "win32" else None
    with _stack() as stack, asyncio.Runner(loop_factory=factory) as runner:
        with stack.processes(scorers) as check:
            runner.run(_decide(stack.settings, earlier, held_out, start_ms, lanes))
            _await_shadow_decisions(stack.settings.database_url, len(held_out), check)
        return _read(stack.settings.database_url, held_out)


@dataclass(frozen=True)
class _Stack:
    """The run's own Postgres, Redis and Kafka, and where the processes log."""

    settings: Settings
    kafka: str
    logs: Path

    @contextlib.contextmanager
    def processes(self, scorers: int) -> Iterator:
        """The relay and the shadow scorers, until the block ends. Yields a check that all
        are still running."""
        env = os.environ | {
            "RISK_DATABASE_URL": self.settings.database_url,
            "RISK_RELAY_DATABASE_URL": self.settings.database_url.replace("risk_app", "risk_relay"),
            "RISK_KAFKA_BOOTSTRAP_SERVERS": self.kafka,
            "RISK_CHALLENGER_RULE_SET": RULES,
            "RISK_CHALLENGER_MODEL": MODEL,
        }
        started: dict[str, tuple[str, subprocess.Popen]] = {}

        def check() -> None:
            for name, (command, process) in started.items():
                if process.poll() is not None:
                    log = (self.logs / f"{name}.log").read_text(errors="replace")
                    raise RuntimeError(f"risk {command} stopped:\n{log[-4000:]}")

        try:
            for number, command in enumerate(["relay"] + ["shadow"] * scorers):
                name = f"{command}-{number}"
                with (self.logs / f"{name}.log").open("wb") as log:
                    process = subprocess.Popen(
                        [sys.executable, "-c", RISK_COMMAND, command],
                        env=env,
                        stdout=log,
                        stderr=subprocess.STDOUT,
                    )
                started[name] = (command, process)
            yield check
        finally:
            for _, process in started.values():
                process.terminate()
                process.wait(timeout=30)


@contextlib.contextmanager
def _stack() -> Iterator[_Stack]:
    # Durability is off: the database is thrown away, and no decision depends on it.
    postgres = PostgresContainer(
        "postgres:18", username="postgres", password="postgres", dbname="plumb"
    ).with_command("postgres -c fsync=off -c synchronous_commit=off")
    postgres.with_copy_into_container(INIT_SQL, "/docker-entrypoint-initdb.d/02-risk.sql")
    with (
        postgres,
        RedisContainer("redis:8") as redis,
        KafkaContainer().with_kraft() as kafka,
        tempfile.TemporaryDirectory() as logs,
    ):
        host, port = postgres.get_container_host_ip(), postgres.get_exposed_port(5432)

        def dsn(user: str) -> str:
            return f"postgresql://{user}:{user}@{host}:{port}/risk"

        migrate(dsn("risk_migrator"))
        bootstrap = kafka.get_bootstrap_server()
        # Before the scorer subscribes: a consumer is slow to notice a topic made later.
        admin = AdminClient({"bootstrap.servers": bootstrap})
        admin.create_topics([NewTopic("risk.decisions", num_partitions=6)])[
            "risk.decisions"
        ].result()
        settings = Settings(
            database_url=dsn("risk_app"),
            redis_url=f"redis://{redis.get_container_host_ip()}:{redis.get_exposed_port(6379)}",
            rule_set=CHAMPION,
            # Generous: a slow call on a busy machine is not what the run measures.
            db_timeout_seconds=30,
            redis_timeout_seconds=30,
        )
        yield _Stack(settings, bootstrap, Path(logs))


async def _decide(
    settings: Settings,
    earlier: list[Transaction],
    held_out: list[Transaction],
    start_ms: int,
    lanes: int,
) -> None:
    clock: ContextVar[datetime] = ContextVar("clock")
    redis = Redis.from_url(settings.redis_url)
    history, velocity = History(redis), Velocity(redis, clock.get)

    async def learn(t: Transaction) -> None:
        body = snapshots.request(t)
        await history.record(
            payment_id=body["payment_id"],
            merchant_id=body["merchant_id"],
            payer_reference=t.payer,
            fingerprint=t.payer,
            amount_cents=t.amount_cents,
        )

    async def warm_up() -> None:
        # Activity older than the longest window can't be in any held-out snapshot, nor
        # can a payment older than the last SAMPLE_SIZE.
        active_from = start_ms - max(ACTIVITY_WINDOWS.values()) * 1000
        by_payer = sorted(earlier, key=attrgetter("payer"))  # stable: still in time order
        for _, own in itertools.groupby(by_payer, attrgetter("payer")):
            own = list(own)
            for t in own[-SAMPLE_SIZE:]:
                await learn(t)
            for t in own:
                if t.at_ms >= active_from:
                    clock.set(snapshots.at(t))
                    await velocity.count(snapshots.request(t))

    done = 0
    started = time.monotonic()

    async def lane(client: httpx.AsyncClient, own: list[Transaction]) -> None:
        nonlocal done
        for t in own:
            clock.set(snapshots.at(t))  # this task's own clock
            reply = await client.post("/v1/decisions", json=snapshots.request(t))
            reply.raise_for_status()
            await learn(t)
            done += 1
            if done % PROGRESS_EVERY == 0:
                rate = done / (time.monotonic() - started)
                print(f"decided {done:,} of {len(held_out):,}, {rate:,.0f}/s", flush=True)

    app = create_app(settings, now=clock.get)
    try:
        await warm_up()
        payers = {payer: i % lanes for i, payer in enumerate(sorted({t.payer for t in held_out}))}
        async with (
            app.router.lifespan_context(app),
            httpx.AsyncClient(
                transport=httpx.ASGITransport(app=app), base_url="http://risk"
            ) as client,
            asyncio.TaskGroup() as tasks,
        ):
            for n in range(lanes):
                tasks.create_task(lane(client, [t for t in held_out if payers[t.payer] == n]))
    finally:
        await redis.aclose()


def _await_shadow_decisions(database_url: str, expected: int, check) -> None:
    """Returns once the shadow scorer has decided every payment."""
    with psycopg.connect(database_url, autocommit=True) as conn:
        logged, changed, said = 0, time.monotonic(), time.monotonic()
        while True:
            check()
            (parked,) = conn.execute("SELECT count(*) FROM shadow_dead_letter").fetchone()
            if parked:
                (error,) = conn.execute("SELECT error FROM shadow_dead_letter LIMIT 1").fetchone()
                raise RuntimeError(f"the shadow scorer parked {parked} event(s): {error}")
            (now,) = conn.execute("SELECT count(*) FROM shadow_decision").fetchone()
            if now == expected:
                return
            if now != logged:
                logged, changed = now, time.monotonic()
            elif time.monotonic() - changed > STALL_SECONDS:
                raise RuntimeError(f"the shadow scorer stopped at {now} of {expected}")
            if time.monotonic() - said > 60:
                print(f"shadow scored {now:,} of {expected:,}", flush=True)
                said = time.monotonic()
            time.sleep(1)


def _read(database_url: str, held_out: list[Transaction]) -> list[Decided]:
    labels = {snapshots.request(t)["attempt_id"]: t for t in held_out}
    with psycopg.connect(database_url) as conn:
        rows = conn.execute(
            "SELECT d.attempt_id::text, d.decided_at, (d.request->>'amount_cents')::bigint,"
            " d.decision, s.decision, s.score, s.duration_ms"
            " FROM decision d JOIN shadow_decision s USING (attempt_id)"
            " ORDER BY d.decided_at, d.attempt_id"
        ).fetchall()
    return [Decided(labels[a].id, *rest, labels[a].is_fraud) for a, *rest in rows]


def save(decided: list[Decided], path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    pq.write_table(pa.Table.from_pylist([asdict(d) for d in decided]), path)


def load(path: Path) -> list[Decided]:
    return [Decided(**row) for row in pq.read_table(path).to_pylist()]


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--raw", type=Path, default=DATA / "raw", help="the dataset's CSV files")
    parser.add_argument("--out", type=Path, default=DATA / "replay.parquet", help="the decisions")
    parser.add_argument("--lanes", type=int, default=8)
    parser.add_argument("--scorers", type=int, default=1, help="shadow scorer processes")
    args = parser.parse_args(argv)

    sparkov.fetch(args.raw)
    decided = run(sparkov.read(args.raw), lanes=args.lanes, scorers=args.scorers)
    save(decided, args.out)
    print(f"replayed {len(decided):,} payments, saved to {args.out}")
    # Imported here: the report reads this module's Decided.
    from fraud import shadow_report

    shadow_report.main(["--decisions", str(args.out)])


if __name__ == "__main__":
    main()
