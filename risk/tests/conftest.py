"""Fixtures: one Testcontainers Postgres per session, set up with the risk role
convention (infra/postgres/init/02-risk.sql), and the FastAPI app in-process."""

import asyncio
import json
import sys
import uuid
from datetime import UTC, datetime, timedelta
from pathlib import Path

import jsonschema
import psycopg
import pytest
from fastapi.testclient import TestClient
from testcontainers.community.kafka import KafkaContainer
from testcontainers.community.postgres import PostgresContainer
from testcontainers.community.redis import RedisContainer

from risk.app import create_app
from risk.config import Settings
from risk.migrate import migrate

if sys.platform == "win32":  # psycopg needs a selector loop, which Windows does not default to
    asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())

REPO = Path(__file__).resolve().parents[2]
INIT_SQL = REPO / "infra" / "postgres" / "init" / "02-risk.sql"
SCHEMAS = REPO / "schemas" / "risk"


@pytest.fixture(scope="session")
def postgres():
    container = PostgresContainer(
        "postgres:18", username="postgres", password="postgres", dbname="plumb"
    )
    container.with_copy_into_container(INIT_SQL, "/docker-entrypoint-initdb.d/02-risk.sql")
    with container:
        yield container


def _dsn(postgres, user: str) -> str:
    host = postgres.get_container_host_ip()
    port = postgres.get_exposed_port(5432)
    return f"postgresql://{user}:{user}@{host}:{port}/risk"


@pytest.fixture(scope="session")
def migrated(postgres):
    migrate(_dsn(postgres, "risk_migrator"))
    return postgres


@pytest.fixture(scope="session")
def redis():
    with RedisContainer("redis:8") as container:
        yield container


@pytest.fixture(scope="session")
def kafka():
    with KafkaContainer().with_kraft() as container:
        yield container


def redis_url(container) -> str:
    return f"redis://{container.get_container_host_ip()}:{container.get_exposed_port(6379)}"


@pytest.fixture
def settings(migrated, redis) -> Settings:
    redis.get_client().flushall()  # velocity counts are per test
    return Settings(
        database_url=_dsn(migrated, "risk_app"),
        redis_url=redis_url(redis),
        db_timeout_seconds=2.0,
    )


@pytest.fixture
def client(settings):
    with TestClient(create_app(settings)) as c:
        yield c


class Clock:
    """A wall clock the test moves."""

    def __init__(self):
        self.t = datetime.now(UTC)

    def __call__(self) -> datetime:
        return self.t

    def advance(self, **delta) -> None:
        self.t += timedelta(**delta)


@pytest.fixture
def clock() -> Clock:
    return Clock()


@pytest.fixture
def timed_risk(settings, clock):
    """The risk API on an injected wall clock."""
    with TestClient(create_app(settings, now=clock)) as c:
        yield Risk(c)


@pytest.fixture
def admin(migrated):
    """The database's operator, to look at what the service left behind."""
    with psycopg.connect(_dsn(migrated, "risk_migrator"), autocommit=True) as conn:
        yield conn


def _schema(name: str) -> jsonschema.Draft202012Validator:
    schema = json.loads((SCHEMAS / name).read_text())
    return jsonschema.Draft202012Validator(schema, format_checker=jsonschema.FormatChecker())


REQUEST_SCHEMA = _schema("decision.request.v1.schema.json")
REPLY_SCHEMA = _schema("decision.reply.v1.schema.json")


class Risk:
    """The risk API as a caller sees it. Every request it sends and every 200 it
    gets back is validated against the shared schema."""

    def __init__(self, client: TestClient):
        self.client = client

    def decide(self, body: dict, *, validate_request: bool = True):
        if validate_request:
            REQUEST_SCHEMA.validate(body)
        response = self.client.post("/v1/decisions", json=body)
        if response.status_code == 200:
            REPLY_SCHEMA.validate(response.json())
        return response


@pytest.fixture
def risk(client) -> Risk:
    return Risk(client)


def attempt(**overrides) -> dict:
    body = {
        "attempt_id": str(uuid.uuid4()),
        "payment_id": str(uuid.uuid4()),
        "merchant_id": "merchant-1",
        "attempt_number": 1,
        "method": "card",
        "amount_cents": 12_500,
        "psp_token": f"tok_{uuid.uuid4().hex}",
    }
    body.update(overrides)
    return body
