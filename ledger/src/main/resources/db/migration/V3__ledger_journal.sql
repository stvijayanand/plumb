-- The journal: entries and their lines (ADR 0004). Append-only: the app role
-- may insert and read, never update or delete. The hardening backstops (the
-- zero-sum trigger, append-only triggers, REVOKE TRUNCATE) come in #71.
--
-- An entry's id is a deterministic hash of its business key, which is stored
-- beside it, with a hash of the payload it was recorded with: replaying the
-- event finds the same entry, and a different payload under the same id is a
-- conflict. The entry sequence orders entries for audit; nothing reads the
-- journal by it.
--
-- A closing entry (a void now; a capture or an expiry later) names the pending
-- entry it closes. UNIQUE (pending_entry_id) lets a pending entry be closed
-- only once.

CREATE SEQUENCE ledger_entry_sequence;

CREATE TABLE ledger_entry (
    id               uuid        PRIMARY KEY,
    business_key     text        NOT NULL UNIQUE,
    kind             text        NOT NULL,
    payload_hash     bytea       NOT NULL,
    sequence         bigint      NOT NULL UNIQUE DEFAULT nextval('ledger_entry_sequence'),
    created_at       timestamptz NOT NULL DEFAULT now(),
    pending_entry_id uuid        UNIQUE REFERENCES ledger_entry (id),
    expires_at       timestamptz
);

CREATE TABLE ledger_line (
    entry_id    uuid     NOT NULL REFERENCES ledger_entry (id),
    line_number smallint NOT NULL,
    account_id  bigint   NOT NULL REFERENCES ledger_account (id),
    side        text     NOT NULL CHECK (side IN ('DEBIT', 'CREDIT')),
    amount      bigint   NOT NULL CHECK (amount > 0),
    PRIMARY KEY (entry_id, line_number)
);

-- A hot account's pending figure is read from its lines, not its balance row.
CREATE INDEX ledger_line_account_id ON ledger_line (account_id);

GRANT SELECT, INSERT ON ledger_entry, ledger_line TO plumb_app;
GRANT USAGE ON SEQUENCE ledger_entry_sequence TO plumb_app;
