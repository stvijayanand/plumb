-- The payment orchestrator's tables (design doc sections 3 and 6), from the
-- tracer bullet #93. These migrations have their own history table,
-- orchestrator_schema_history, and run last: after the ledger's and the
-- outbox's.

-- Tier terms (ADR 0013): what a capture is recorded under. Moving merchants
-- between tiers is out of scope.
CREATE TABLE merchant_tier (
    tier                text         PRIMARY KEY,
    delay_after_capture integer      NOT NULL CHECK (delay_after_capture >= 1),
    reserve_percentage  numeric(5,2) NOT NULL
        CHECK (reserve_percentage >= 0 AND reserve_percentage <= 100)
);

INSERT INTO merchant_tier (tier, delay_after_capture, reserve_percentage) VALUES
    ('new',         7, 10),
    ('established', 2,  0);

-- A merchant and its API key, stored as a SHA-256 hash: never the key itself.
CREATE TABLE merchant (
    id           text        PRIMARY KEY,
    tier         text        NOT NULL REFERENCES merchant_tier (tier),
    api_key_hash bytea       NOT NULL UNIQUE,
    created_at   timestamptz NOT NULL DEFAULT now()
);

-- A payment: one invoice payment from a payer, with up to 3 counted
-- attempts. UNIQUE (merchant_id, idempotency_key) is the permanent backstop
-- to the 7-day idempotency records (ADR 0007). version is raised on every
-- change and is the aggregate_version of its payments events.
CREATE TABLE payment (
    id                uuid        PRIMARY KEY,
    merchant_id       text        NOT NULL REFERENCES merchant (id),
    idempotency_key   text        NOT NULL,
    method            text        NOT NULL CHECK (method IN ('card', 'ach')),
    amount            bigint      NOT NULL CHECK (amount > 0),
    psp_token         text        NOT NULL,
    invoice_reference text        NOT NULL,
    state             text        NOT NULL,
    version           bigint      NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at        timestamptz NOT NULL DEFAULT now(),
    UNIQUE (merchant_id, idempotency_key)
);

-- What the capture worker polls.
CREATE INDEX payment_to_capture ON payment (created_at)
    WHERE state = 'authorized' AND method = 'card';

-- An attempt: one try at collecting the payment, scored afresh, pinned to one
-- PSP, with its own PSP idempotency keys (<attempt id>:<operation>). Its risk
-- outcome (the risk decision, or the fallback) is set once, in T2: a decision
-- names its rule set, a fallback its fallback policy.
CREATE TABLE attempt (
    id                  uuid    PRIMARY KEY,
    payment_id          uuid    NOT NULL REFERENCES payment (id),
    number              integer NOT NULL CHECK (number >= 1),
    psp                 text    NOT NULL,
    state               text    NOT NULL,
    risk_outcome         text,
    risk_fallback        boolean,
    risk_rule_set        text,
    risk_fallback_policy text,
    psp_reference       text,
    authorized_amount   bigint  NOT NULL DEFAULT 0 CHECK (authorized_amount >= 0),
    captured_amount     bigint  NOT NULL DEFAULT 0 CHECK (captured_amount >= 0),
    UNIQUE (payment_id, number)
);

-- API idempotency records (ADR 0007), unique per merchant. A record is in
-- progress until its response is saved; locked_until is wall-clock time.
CREATE TABLE idempotency_record (
    merchant_id   text        NOT NULL REFERENCES merchant (id),
    key           text        NOT NULL CHECK (length(key) BETWEEN 1 AND 255),
    endpoint      text        NOT NULL,
    request_hash  bytea       NOT NULL,
    status        text        NOT NULL CHECK (status IN ('in_progress', 'completed')),
    locked_until  timestamptz NOT NULL,
    resource_id   text,
    response_code integer,
    response_body text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (merchant_id, key),
    CHECK (status = 'in_progress' OR (response_code IS NOT NULL AND response_body IS NOT NULL))
);

GRANT SELECT ON merchant_tier TO plumb_app;
GRANT SELECT, INSERT ON merchant TO plumb_app;
GRANT SELECT, INSERT, UPDATE ON payment TO plumb_app;
GRANT SELECT, INSERT, UPDATE ON attempt TO plumb_app;
-- DELETE comes with the 7-day purge.
GRANT SELECT, INSERT, UPDATE ON idempotency_record TO plumb_app;
