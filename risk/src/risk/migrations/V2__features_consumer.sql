-- The features consumer's inbox and dead-letter table (ADR 0009: an aggregating
-- consumer dedupes through an inbox and parks what it cannot apply).

-- Events whose effect on the payer's history has been applied. It is the consumer's
-- record of what Redis has absorbed, so the consumer empties it when Redis was lost.
CREATE TABLE inbox (
    id          bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id    uuid        NOT NULL UNIQUE,
    received_at timestamptz NOT NULL DEFAULT now()
);

-- Events the consumer could not apply, kept as received so `risk redrive` can
-- replay them once the cause is fixed.
CREATE TABLE dead_letter (
    id           bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    topic        text        NOT NULL,
    partition    integer     NOT NULL,
    kafka_offset bigint      NOT NULL,
    event_id     text,
    value        bytea       NOT NULL,
    error        text        NOT NULL,
    parked_at    timestamptz NOT NULL DEFAULT now(),
    redriven_at  timestamptz
);

CREATE INDEX dead_letter_parked ON dead_letter (id) WHERE redriven_at IS NULL;

GRANT SELECT, INSERT, DELETE ON inbox TO risk_app;
GRANT SELECT, INSERT, UPDATE ON dead_letter TO risk_app;
