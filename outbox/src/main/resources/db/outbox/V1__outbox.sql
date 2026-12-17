-- The outbox (ADR 0009): every event a Java module publishes is a row here,
-- written as the last write of the transaction that caused it. A relay (a
-- later spec) sends unpublished rows to Kafka in id order.
--
-- These migrations have their own history table, outbox_schema_history, so
-- the outbox module can be migrated by any application that imports it. They
-- run after the ledger's and before the application's own.
--
-- outbox_aggregate holds each aggregate's latest aggregate_version. Appending
-- an event bumps it, which locks the aggregate's row until commit: the event's
-- id is taken after that lock, so ids for one aggregate follow commit order.

CREATE TABLE outbox (
    id                bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id          uuid        NOT NULL UNIQUE,
    topic             text        NOT NULL,
    type              text        NOT NULL,
    schema_version    integer     NOT NULL CHECK (schema_version >= 1),
    aggregate_type    text        NOT NULL,
    aggregate_id      text        NOT NULL,
    aggregate_version bigint      NOT NULL CHECK (aggregate_version >= 1),
    occurred_at       timestamptz NOT NULL,
    traceparent       text,
    payload           jsonb       NOT NULL,
    published_at      timestamptz,
    UNIQUE (aggregate_type, aggregate_id, aggregate_version)
);

-- What the relay polls: rows not yet published, in id order.
CREATE INDEX outbox_unpublished ON outbox (id) WHERE published_at IS NULL;

CREATE TABLE outbox_aggregate (
    aggregate_type text   NOT NULL,
    aggregate_id   text   NOT NULL,
    version        bigint NOT NULL CHECK (version >= 1),
    PRIMARY KEY (aggregate_type, aggregate_id)
);

-- The app role appends and reads; publishing (UPDATE published_at) and the
-- purge come with the relay.
GRANT SELECT, INSERT ON outbox TO plumb_app;
GRANT SELECT, INSERT, UPDATE ON outbox_aggregate TO plumb_app;
