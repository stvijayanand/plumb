-- The decision log and its outbox (design doc section 9, ADR 0009). Each decision
-- row and its outbox row are written in one transaction, before the reply.

CREATE TABLE decision (
    id            bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    attempt_id    uuid        NOT NULL UNIQUE,
    payment_id    uuid        NOT NULL,
    merchant_id   text        NOT NULL,
    rule_set      text        NOT NULL,
    decision      text        NOT NULL CHECK (decision IN ('approve', 'step_up', 'review', 'decline')),
    reason_codes  text[]      NOT NULL,
    rule_results  jsonb       NOT NULL,
    request       jsonb       NOT NULL,
    snapshot      jsonb       NOT NULL,
    decided_at    timestamptz NOT NULL,
    duration_ms   double precision NOT NULL CHECK (duration_ms >= 0)
);

CREATE INDEX decision_payment ON decision (payment_id);

-- ADR 0009's envelope. A relay publishes these in Phase 4; until then rows wait here.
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

CREATE INDEX outbox_unpublished ON outbox (id) WHERE published_at IS NULL;

-- Each aggregate's latest version; bumping it locks the aggregate until commit.
CREATE TABLE outbox_aggregate (
    aggregate_type text   NOT NULL,
    aggregate_id   text   NOT NULL,
    version        bigint NOT NULL CHECK (version >= 1),
    PRIMARY KEY (aggregate_type, aggregate_id)
);

GRANT SELECT, INSERT ON decision, outbox TO risk_app;
GRANT SELECT, INSERT, UPDATE ON outbox_aggregate TO risk_app;
