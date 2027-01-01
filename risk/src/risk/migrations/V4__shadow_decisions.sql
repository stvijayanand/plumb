-- The shadow scorer (#174). A challenger's decision for a live decision's attempt, never
-- enforced, in a table of its own so nothing that reads `decision` can see it. The snapshot
-- is the live decision's; it is not copied.

CREATE TABLE shadow_decision (
    id                bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    attempt_id        uuid        NOT NULL REFERENCES decision (attempt_id),
    challenger        text        NOT NULL,
    rule_set          text        NOT NULL,
    model_version     text,
    decision          text        NOT NULL CHECK (decision IN ('approve', 'step_up', 'review', 'decline')),
    reason_codes      text[]      NOT NULL,
    rule_results      jsonb       NOT NULL,
    score             double precision,
    top_contributions jsonb,
    scored_at         timestamptz NOT NULL,
    duration_ms       double precision NOT NULL CHECK (duration_ms >= 0),
    -- One per challenger, however often the live decision's event arrives.
    UNIQUE (attempt_id, challenger),
    CHECK ((model_version IS NULL) = (score IS NULL)),
    CHECK ((model_version IS NULL) = (top_contributions IS NULL))
);

-- The events the scorer could not apply, kept for `risk shadow-redrive`. Apart from the
-- features consumer's `dead_letter`, whose redrive would take one of these for an event it
-- has nothing to learn from, and drop it. Each names the challenger that failed it: only
-- that challenger's redrive takes it, so switching challengers loses none of its decisions.
CREATE TABLE shadow_dead_letter (
    id           bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    challenger   text        NOT NULL,
    topic        text        NOT NULL,
    partition    integer     NOT NULL,
    kafka_offset bigint      NOT NULL,
    event_id     text,
    value        bytea       NOT NULL,
    error        text        NOT NULL,
    parked_at    timestamptz NOT NULL DEFAULT now(),
    redriven_at  timestamptz
);

CREATE INDEX shadow_dead_letter_parked ON shadow_dead_letter (id) WHERE redriven_at IS NULL;

GRANT SELECT, INSERT ON shadow_decision TO risk_app;
GRANT SELECT, INSERT, UPDATE ON shadow_dead_letter TO risk_app;
