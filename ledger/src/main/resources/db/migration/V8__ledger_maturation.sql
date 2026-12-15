-- The maturation run (ADR 0014, #75) empties a merchant's maturity buckets
-- that are due, under the lock on the merchant's maturing balance row, so
-- the buckets keep summing to the maturing balance. An emptied bucket is
-- deleted rather than left at zero.

GRANT DELETE ON ledger_maturity_bucket TO plumb_app;

-- The run also moves the capture records whose money was in those buckets
-- from maturing to available; this index finds them per merchant.
CREATE INDEX ledger_capture_maturing
    ON ledger_capture (merchant_id, maturity_date)
    WHERE location = 'MATURING';
