"""A small forward-only migrator: runs migrations/V<n>__*.sql in order, once each,
as the migration role, and records them in risk.schema_history."""

import re
import time
from pathlib import Path

import psycopg

MIGRATIONS = Path(__file__).resolve().parent / "migrations"
LOCK_KEY = 0x706C756D62000003  # arbitrary, fixed: one migrator at a time


def migrate(dsn: str, *, wait_seconds: float = 30.0) -> list[str]:
    """Applies the pending migrations and returns their names. Waits for the
    database to accept connections for up to wait_seconds."""
    deadline = time.monotonic() + wait_seconds
    while True:
        try:
            conn = psycopg.connect(dsn, autocommit=True)
            break
        except psycopg.OperationalError:
            if time.monotonic() > deadline:
                raise
            time.sleep(0.5)
    applied: list[str] = []
    with conn:
        conn.execute("SELECT pg_advisory_lock(%s)", (LOCK_KEY,))
        conn.execute(
            "CREATE TABLE IF NOT EXISTS schema_history ("
            "version integer PRIMARY KEY, name text NOT NULL, applied_at timestamptz NOT NULL"
            " DEFAULT now())"
        )
        done = {v for (v,) in conn.execute("SELECT version FROM schema_history").fetchall()}
        for path in sorted(MIGRATIONS.glob("V*__*.sql"), key=_version):
            version = _version(path)
            if version in done:
                continue
            with conn.transaction():
                conn.execute(path.read_text())
                conn.execute(
                    "INSERT INTO schema_history (version, name) VALUES (%s, %s)",
                    (version, path.name),
                )
            applied.append(path.name)
        conn.execute("SELECT pg_advisory_unlock(%s)", (LOCK_KEY,))
    return applied


def _version(path: Path) -> int:
    match = re.match(r"V(\d+)__", path.name)
    assert match, path.name
    return int(match.group(1))
