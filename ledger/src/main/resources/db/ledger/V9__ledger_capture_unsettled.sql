-- What each capture still holds in unsettled (ADR 0006, #77, #79). A
-- merchant's unsettled balance is one row, but settlement debits it capture
-- by capture, so the ledger keeps each unsettled capture's share: the capture
-- puts its amount less the platform fee in, and a refund or payer ACH return
-- takes from it, either as the reversed payment's own money or as the
-- waterfall's unsettled step. Settlement debits exactly this and holds back
-- the reserve percentage of it. Once a capture settles the column no longer
-- changes. The unsettled captures' shares sum to the merchant's unsettled
-- balance, and change only under the lock on that balance row.
--
-- Existing rows are filled from their capture entries: what the capture put
-- into unsettled, which is what a settled capture's settlement debited. Refunds
-- recorded before this migration aren't taken off; no ledger holding them
-- has been deployed.

ALTER TABLE ledger_capture ADD COLUMN unsettled bigint;

UPDATE ledger_capture c
SET unsettled = (
    SELECT coalesce(sum(CASE l.side WHEN 'CREDIT' THEN l.amount ELSE -l.amount END), 0)
    FROM ledger_line l
    JOIN ledger_account a ON a.id = l.account_id
    WHERE l.entry_id = c.entry_id AND a.type = 'UNSETTLED'
);

ALTER TABLE ledger_capture
    ALTER COLUMN unsettled SET NOT NULL,
    ADD CHECK (unsettled >= 0);

GRANT UPDATE (unsettled) ON ledger_capture TO plumb_app;

-- The waterfall's unsettled step reads a merchant's unsettled captures,
-- oldest first.
CREATE INDEX ledger_capture_unsettled
    ON ledger_capture (merchant_id, captured_on, payment_id)
    WHERE location = 'UNSETTLED';
