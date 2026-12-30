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
