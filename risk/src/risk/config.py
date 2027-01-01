import os
from dataclasses import dataclass, field
from pathlib import Path

DEFAULT_SCHEMA_DIR = Path(__file__).resolve().parents[3] / "schemas" / "risk"


@dataclass(frozen=True)
class Settings:
    """Configuration, from the environment in the running service."""

    # The decision log, as the service's own role (infra/postgres/init/02-risk.sql).
    database_url: str
    # Redis, for the velocity counts. Without it the service decides nothing.
    redis_url: str
    # The live rule set (`plumb.risk.rule-set` in the spec).
    rule_set: str = "rules-v3"
    # Bounds every database call, so a Postgres that stops answering is a 503, not a hang.
    db_timeout_seconds: float = 2.0
    # Bounds every Redis call, so a Redis that stops answering is a 503, not a hang.
    redis_timeout_seconds: float = 0.5
    # If set, the service applies its migrations at start, as the migration role.
    migrator_database_url: str | None = None
    # Kafka, for the features consumer, and for the decision service to read the consumer's
    # lag for /metrics (decisions do not use it). Without it, no lag is exported.
    kafka_bootstrap_servers: str | None = None
    # Bounds the broker calls, all together, when /metrics reads the lag.
    kafka_timeout_seconds: float = 2.0
    payments_topic: str = "payments"
    consumer_group: str = "risk-features"
    schema_dir: Path = field(default=DEFAULT_SCHEMA_DIR)
    # Where risk.decision.v1.schema.json is (schemas/events in the repository).
    event_schema_dir: Path | None = None

    @classmethod
    def from_env(cls) -> "Settings":
        env = os.environ
        return cls(
            database_url=env["RISK_DATABASE_URL"],
            redis_url=env["RISK_REDIS_URL"],
            redis_timeout_seconds=float(env.get("RISK_REDIS_TIMEOUT_SECONDS", "0.5")),
            rule_set=env.get("RISK_RULE_SET", "rules-v3"),
            db_timeout_seconds=float(env.get("RISK_DB_TIMEOUT_SECONDS", "2.0")),
            migrator_database_url=env.get("RISK_MIGRATOR_DATABASE_URL"),
            kafka_timeout_seconds=float(env.get("RISK_KAFKA_TIMEOUT_SECONDS", "2.0")),
            kafka_bootstrap_servers=env.get("RISK_KAFKA_BOOTSTRAP_SERVERS"),
            payments_topic=env.get("RISK_PAYMENTS_TOPIC", "payments"),
            consumer_group=env.get("RISK_CONSUMER_GROUP", "risk-features"),
            schema_dir=Path(env.get("RISK_SCHEMA_DIR", str(DEFAULT_SCHEMA_DIR))),
            event_schema_dir=Path(d) if (d := env.get("RISK_EVENT_SCHEMA_DIR")) else None,
        )


@dataclass(frozen=True)
class RelaySettings:
    """The outbox relay's configuration. It has its own because it is its own process and
    role, and needs neither Redis nor the decision log."""

    # The risk database, as the relay's role, risk_relay.
    database_url: str
    kafka_bootstrap_servers: str
    # Created if missing, before anything is published.
    topics: tuple[str, ...] = ("risk.decisions",)
    partitions: int = 6
    batch_size: int = 100
    poll_interval_seconds: float = 0.5
    # About the longest a batch waits for Kafka before it is rolled back, to be sent again.
    send_timeout_seconds: float = 30.0
    purge_age_seconds: float = 7 * 24 * 3600
    purge_batch_size: int = 1000

    @classmethod
    def from_env(cls) -> "RelaySettings":
        env = os.environ
        return cls(
            database_url=env["RISK_RELAY_DATABASE_URL"],
            kafka_bootstrap_servers=env["RISK_KAFKA_BOOTSTRAP_SERVERS"],
        )


@dataclass(frozen=True)
class ShadowSettings:
    """The shadow scorer's configuration (and its redrive's). It is its own process, and
    needs no Redis: it reads the snapshot the decision log holds."""

    # The risk database, as the service's own role.
    database_url: str
    kafka_bootstrap_servers: str
    # The challenger: a rule set, with a fraud model or without. The champion is
    # RISK_RULE_SET, the decision service's.
    rule_set: str
    model: str | None = None
    topic: str = "risk.decisions"
    consumer_group: str = "risk-shadow"
    # How long the challenger may take on one event before it is given up on and the event
    # parked. Far above a healthy one: it is for a challenger that hangs, not a slow one.
    score_timeout_seconds: float = 5.0
    event_schema_dir: Path | None = None

    @classmethod
    def from_env(cls) -> "ShadowSettings":
        env = os.environ
        if not env.get("RISK_CHALLENGER_RULE_SET"):
            raise ValueError("RISK_CHALLENGER_RULE_SET is not set")
        return cls(
            database_url=env["RISK_DATABASE_URL"],
            kafka_bootstrap_servers=env["RISK_KAFKA_BOOTSTRAP_SERVERS"],
            rule_set=env["RISK_CHALLENGER_RULE_SET"],
            model=env.get("RISK_CHALLENGER_MODEL") or None,
            consumer_group=env.get("RISK_SHADOW_CONSUMER_GROUP", "risk-shadow"),
            score_timeout_seconds=float(env.get("RISK_SHADOW_SCORE_TIMEOUT_SECONDS", "5.0")),
            event_schema_dir=Path(d) if (d := env.get("RISK_EVENT_SCHEMA_DIR")) else None,
        )
