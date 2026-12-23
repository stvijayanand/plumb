-- When the PSP reported an ACH debit's or refund's success, on the simulated
-- clock (#134): the succeeded wait counts from then, as processing counts from
-- the PSP's acceptance (V11's submitted_at), not from when Plumb learned of
-- it, which may be days later if the success's webhook was lost. Null for one
-- that hasn't succeeded, and for one that succeeded before this ran: its wait
-- is already set.
ALTER TABLE attempt
    ADD COLUMN succeeded_at timestamptz;

ALTER TABLE refund
    ADD COLUMN succeeded_at timestamptz;
