-- Webhook intake (#96): the inbox of PSP facts, and reconciliation breaks.

-- The inbox: every PSP fact a webhook delivered, stored once per (psp,
-- psp_event_id) however often it is delivered. The webhook is answered 2xx
-- only once its row commits. The inbox worker applies each fact through the
-- apply-PSP-fact function and records the outcome in the same transaction:
-- applied, ignored (a duplicate or out of order), break (raised as a
-- reconciliation break) or unhandled (a fact type no transition handles yet,
-- or an attempt Plumb has no record of). Unhandled facts are kept, so the
-- tickets that add their transitions can apply them. received_at and
-- processed_at are wall-clock operational times, like created_at elsewhere.
CREATE TABLE psp_inbox (
    id           bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    psp          text        NOT NULL,
    psp_event_id text        NOT NULL,
    type         text        NOT NULL,
    attempt_id   text        NOT NULL,
    fact         jsonb       NOT NULL,
    received_at  timestamptz NOT NULL DEFAULT now(),
    processed_at timestamptz,
    outcome      text        CHECK (outcome IN ('applied', 'ignored', 'break', 'unhandled')),
    UNIQUE (psp, psp_event_id),
    CHECK ((processed_at IS NULL) = (outcome IS NULL))
);

-- What the inbox worker polls: facts not yet applied, in the order they came.
CREATE INDEX psp_inbox_unprocessed ON psp_inbox (id) WHERE processed_at IS NULL;
CREATE INDEX psp_inbox_attempt ON psp_inbox (attempt_id);

-- A reconciliation break: a PSP fact that contradicts the payment's history,
-- left for a person to investigate. Nothing else changes. One per fact,
-- however often the fact arrives (in a PSP call's answer and by webhook).
-- Each is published as a break.raised event on the payment's payments stream.
-- raised_at is simulated time (ADR 0015). The other kinds (a refund that failed
-- after it succeeded, an ACH return after a full refund) come with their
-- tickets; classification and ticketing come in Phase 5.
CREATE TABLE reconciliation_break (
    id           uuid        PRIMARY KEY,
    kind         text        NOT NULL CHECK (kind IN ('contradictory_fact')),
    payment_id   uuid        NOT NULL REFERENCES payment (id),
    psp          text        NOT NULL,
    psp_event_id text        NOT NULL,
    fact         jsonb       NOT NULL,
    raised_at    timestamptz NOT NULL,
    UNIQUE (psp, psp_event_id)
);

GRANT SELECT, INSERT, UPDATE ON psp_inbox TO plumb_app;
GRANT SELECT, INSERT ON reconciliation_break TO plumb_app;
