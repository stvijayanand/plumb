"""The decision log: the decision row and its outbox row, in one transaction."""

import json
import uuid
from datetime import datetime
from pathlib import Path

import jsonschema
from psycopg import AsyncConnection
from psycopg.rows import dict_row
from psycopg.types.json import Jsonb

EVENT_SCHEMA = (
    Path(__file__).resolve().parents[3] / "schemas" / "events" / "risk.decision.v1.schema.json"
)


def event_validator(schema_dir: Path | None = None) -> jsonschema.Draft202012Validator:
    path = (schema_dir / "risk.decision.v1.schema.json") if schema_dir else EVENT_SCHEMA
    return jsonschema.Draft202012Validator(
        json.loads(path.read_text()), format_checker=jsonschema.FormatChecker()
    )


# Stable namespace, so an attempt's outbox event id is the same however often it is derived.
EVENT_NAMESPACE = uuid.UUID("7c0a1d7e-3c1b-5a53-9d4e-0f5b2a6c9a10")

COLUMNS = (
    "attempt_id, payment_id, merchant_id, rule_set, decision, reason_codes, "
    "rule_results, request, snapshot, decided_at, duration_ms"
)


def entry_json(row: dict) -> dict:
    return {
        **row,
        "attempt_id": str(row["attempt_id"]),
        "payment_id": str(row["payment_id"]),
        "decided_at": row["decided_at"].isoformat(),
    }


async def find(conn: AsyncConnection, attempt_id: str) -> dict | None:
    async with conn.cursor(row_factory=dict_row) as cur:
        await cur.execute(f"SELECT {COLUMNS} FROM decision WHERE attempt_id = %s", (attempt_id,))
        row = await cur.fetchone()
    return entry_json(row) if row else None


async def record(
    conn: AsyncConnection,
    *,
    request: dict,
    snapshot: dict,
    rule_set: str,
    decision: str,
    reason_codes: list[str],
    rule_results: list[dict],
    decided_at: datetime,
    duration_ms: float,
    event_schema: jsonschema.Draft202012Validator,
) -> bool:
    """Writes the decision and its outbox row in one transaction. Returns False,
    writing nothing, if the attempt id is already in the log."""
    async with conn.transaction():
        cur = await conn.execute(
            "INSERT INTO decision (attempt_id, payment_id, merchant_id, rule_set, decision,"
            " reason_codes, rule_results, request, snapshot, decided_at, duration_ms)"
            " VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)"
            " ON CONFLICT (attempt_id) DO NOTHING",
            (
                request["attempt_id"],
                request["payment_id"],
                request["merchant_id"],
                rule_set,
                decision,
                reason_codes,
                Jsonb(rule_results),
                Jsonb(request),
                Jsonb(snapshot),
                decided_at,
                duration_ms,
            ),
        )
        if cur.rowcount == 0:
            return False
        # The outbox insert is the last write (ADR 0009): the aggregate row is locked
        # first, so event ids for one payment follow commit order.
        payment_id = request["payment_id"]
        cur = await conn.execute(
            "INSERT INTO outbox_aggregate (aggregate_type, aggregate_id, version)"
            " VALUES ('payment', %s, 1)"
            " ON CONFLICT (aggregate_type, aggregate_id)"
            " DO UPDATE SET version = outbox_aggregate.version + 1 RETURNING version",
            (payment_id,),
        )
        (version,) = await cur.fetchone()
        payload = {
            "attempt_id": request["attempt_id"],
            "payment_id": payment_id,
            "merchant_id": request["merchant_id"],
            "attempt_number": request["attempt_number"],
            "method": request["method"],
            "amount_cents": request["amount_cents"],
            "rule_set": rule_set,
            "decision": decision,
            "reason_codes": reason_codes,
            "rule_results": rule_results,
            "decided_at": decided_at.isoformat(),
        }
        event_schema.validate(payload)  # a payload breaking its schema rolls back (ADR 0009)
        await conn.execute(
            "INSERT INTO outbox (event_id, topic, type, schema_version, aggregate_type,"
            " aggregate_id, aggregate_version, occurred_at, payload)"
            " VALUES (%s, 'risk.decisions', 'risk.decision', 1, 'payment', %s, %s, %s, %s)",
            (
                uuid.uuid5(EVENT_NAMESPACE, request["attempt_id"]),
                payment_id,
                version,
                decided_at,
                Jsonb(json.loads(json.dumps(payload))),
            ),
        )
    return True
