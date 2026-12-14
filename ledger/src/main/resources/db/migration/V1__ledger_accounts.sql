-- Ledger accounts and their balance rows (ADR 0004, design doc sections 4 and 5).
--
-- An account is one row of the chart of accounts for one owner: the platform,
-- a PSP (PSP clearing) or a merchant. Its type fixes its normal side.
--
-- A balance row is the always-current snapshot of an account's lines. It is
-- mutable and is not a journal table; the lines stay the source of truth.
--   posted_*   totals of the account's lines in posted entries.
--   pending_*  totals of its lines in pending entries not yet closed (open
--              authorization holds). Pending legs on a hot account (PSP
--              clearing) don't touch its balance row, so a hot account's
--              pending totals here stay zero; its pending figure is computed
--              from the journal (ADR 0004, amended by #70).
-- Balance limits apply to posted balances only: merchant payable accounts are
-- credit-normal and may never have more posted debits than posted credits.

CREATE TABLE ledger_account (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    type        text   NOT NULL,
    owner       text   NOT NULL,
    normal_side text   NOT NULL CHECK (normal_side IN ('DEBIT', 'CREDIT')),
    UNIQUE (type, owner)
);

CREATE TABLE ledger_balance (
    account_id       bigint  PRIMARY KEY REFERENCES ledger_account (id),
    merchant_payable boolean NOT NULL,
    posted_debits    bigint  NOT NULL DEFAULT 0 CHECK (posted_debits >= 0),
    posted_credits   bigint  NOT NULL DEFAULT 0 CHECK (posted_credits >= 0),
    pending_debits   bigint  NOT NULL DEFAULT 0 CHECK (pending_debits >= 0),
    pending_credits  bigint  NOT NULL DEFAULT 0 CHECK (pending_credits >= 0),
    CONSTRAINT merchant_payable_posted_balance_non_negative
        CHECK (NOT merchant_payable OR posted_credits >= posted_debits)
);

-- Opening a merchant's accounts inserts accounts and balance rows; postings
-- update balance rows. Nothing deletes either.
GRANT SELECT, INSERT ON ledger_account TO plumb_app;
GRANT SELECT, INSERT, UPDATE ON ledger_balance TO plumb_app;
