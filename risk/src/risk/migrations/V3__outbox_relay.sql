-- The outbox relay (ADR 0009, #171) connects as its own role, risk_relay
-- (infra/postgres/init/02-risk.sql). It reads unpublished rows, locking them with
-- FOR UPDATE, marks each one published once Kafka has acknowledged it, and deletes
-- rows published long ago. The app role keeps SELECT, INSERT: it appends, never
-- publishes. The same grants as the orchestrator's outbox has (db/outbox/V2, V3).

GRANT SELECT, UPDATE (published_at), DELETE ON outbox TO risk_relay;

-- The purge deletes the oldest published rows first, through this index.
CREATE INDEX outbox_published ON outbox (published_at) WHERE published_at IS NOT NULL;

-- When the row was written, on Postgres's clock, which the lag metric measures from.
-- Rows already here get the time of this migration.
ALTER TABLE outbox ADD COLUMN created_at timestamptz NOT NULL DEFAULT clock_timestamp();
