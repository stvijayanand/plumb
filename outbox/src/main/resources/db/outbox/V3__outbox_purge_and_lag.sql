-- The purge of published rows and the relay lag metric (ADR 0009, #129).
--
-- The purge deletes rows published longer ago than its purge age (7 days by
-- default), on the wall clock, as published_at is. It runs as plumb_relay, the
-- outbox's operational role, which gets DELETE here and nowhere else; the app
-- role still only appends and reads. A role of its own would buy nothing:
-- plumb_relay can already mark any row published, which takes it out of
-- delivery as surely as deleting it would. The purge deletes in batches, oldest
-- first, through this index. Backfills read the source tables, not the outbox.

CREATE INDEX outbox_published ON outbox (published_at) WHERE published_at IS NOT NULL;

GRANT DELETE ON outbox TO plumb_relay;

-- The lag metric is the age of the oldest unpublished row on the wall clock.
-- occurred_at is on the simulated clock (ADR 0015), which may stand still or
-- jump by days, so each row also records when it was written, on Postgres's
-- wall clock: the moment of the insert, the last write of its transaction.
-- Rows already here get the time of this migration.

ALTER TABLE outbox ADD COLUMN created_at timestamptz NOT NULL DEFAULT clock_timestamp();
