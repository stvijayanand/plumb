-- Maturity buckets (ADR 0014, #74): each merchant's maturing balance, split by
-- maturity date. Settlement adds each capture's credit to maturing to the
-- bucket for the capture's maturity date; the maturation run (#75) empties
-- the buckets that are due. The buckets sum to the merchant's maturing
-- balance, which reconciliation checks.
--
-- A mutable snapshot table, like ledger_balance and ledger_capture, not a
-- journal table: the journal stays the source of truth for money. A posting
-- changes a merchant's buckets only while it holds the lock on that
-- merchant's maturing balance row.

CREATE TABLE ledger_maturity_bucket (
    merchant_id   text   NOT NULL,
    maturity_date date   NOT NULL,
    amount        bigint NOT NULL CHECK (amount >= 0),
    PRIMARY KEY (merchant_id, maturity_date),
    CHECK (extract(isodow FROM maturity_date) < 6)
);

GRANT SELECT, INSERT, UPDATE ON ledger_maturity_bucket TO plumb_app;
