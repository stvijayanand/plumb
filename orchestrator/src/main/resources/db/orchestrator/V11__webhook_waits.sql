-- Lost webhook-only PSP facts (#119): some PSP facts reach the orchestrator
-- only by webhook (an ACH debit's success, failure or return, an
-- authorization's expiry, the PSP giving up on step up, a step up's
-- authorized, an ACH refund's success or later failure). A payment or refund
-- waiting on one is queried at the PSP once it has waited too long, and the
-- facts the PSP answers are applied as a webhook's would be.
--
-- query_due_at is when, on the simulated clock: set as the payment (or the
-- refund) enters a state that waits on such a fact, and after each query that
-- finds the PSP not yet done; null when it waits on none. It counts only while
-- the payment stays in a waiting state.
ALTER TABLE payment
    ADD COLUMN query_due_at timestamptz;

ALTER TABLE refund
    ADD COLUMN query_due_at timestamptz;

-- A payment or refund already waiting when this runs is queried at once (at
-- the next clock step or sweep): when it entered its state isn't recorded. A
-- refund or card payment that waits on no such fact is queried once, and
-- that changes nothing. On a fresh database there is no clock row yet, and
-- nothing to backfill.
UPDATE payment SET query_due_at = (SELECT now FROM simulated_clock)
    WHERE state IN ('awaiting_step_up', 'authorized', 'in_review', 'processing', 'succeeded');

UPDATE refund SET query_due_at = (SELECT now FROM simulated_clock)
    WHERE (state = 'requested' AND psp_reference IS NOT NULL) OR state = 'succeeded';

-- What the due job polls.
CREATE INDEX payment_query_due ON payment (query_due_at)
    WHERE state IN ('awaiting_step_up', 'authorized', 'in_review', 'processing', 'succeeded');

CREATE INDEX refund_query_due ON refund (query_due_at)
    WHERE state IN ('requested', 'succeeded');
