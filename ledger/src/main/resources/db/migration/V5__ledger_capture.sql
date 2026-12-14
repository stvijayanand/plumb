-- Capture records (ADRs 0013 and 0014, #72): what the ledger keeps about each
-- capture beside its entry. One per payment, written in the capture's
-- transaction.
--
-- maturity_date (captured_on plus the tier's delay after capture in business
-- days, a weekend capture counting from the next Monday) and
-- reserve_percentage are fixed when the capture posts and never change: a
-- merchant that graduates, or whose escalation level changes, keeps the old
-- terms on earlier captures. Only location moves, as settlement and the
-- maturation run move the capture's money.
--
-- This is a mutable snapshot table, not a journal table: the journal stays the
-- source of truth for money. The app role may update the location column only,
-- so the fixed terms are fixed by privilege as well as by code.

CREATE TABLE ledger_capture (
    payment_id         text         PRIMARY KEY,
    merchant_id        text         NOT NULL,
    entry_id           uuid         NOT NULL UNIQUE REFERENCES ledger_entry (id),
    captured_on        date         NOT NULL,
    maturity_date      date         NOT NULL,
    reserve_percentage numeric(5,2) NOT NULL
        CHECK (reserve_percentage BETWEEN 0 AND 100),
    location           text         NOT NULL
        CHECK (location IN ('UNSETTLED', 'MATURING', 'AVAILABLE')),
    CHECK (maturity_date >= captured_on),
    CHECK (extract(isodow FROM maturity_date) < 6)
);

GRANT SELECT, INSERT ON ledger_capture TO plumb_app;
GRANT UPDATE (location) ON ledger_capture TO plumb_app;
