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
-- the payment stays in a waiting state. query_until is when rechecks stop:
-- the return window's close, for an ACH debit or refund that succeeded; null
-- for as long as it waits.
ALTER TABLE payment
    ADD COLUMN query_due_at timestamptz,
    ADD COLUMN query_until  timestamptz;

ALTER TABLE refund
    ADD COLUMN query_due_at timestamptz,
    ADD COLUMN query_until  timestamptz;

-- The PSP's times a wait counts from, on the simulated clock: when it
-- authorized the card (its authorization expires from then), and when it
-- accepted the ACH debit (it settles from then). A payment approved out of
-- review, or left processing by a cancel too late, doesn't restart its wait.
ALTER TABLE attempt
    ADD COLUMN authorized_at timestamptz,
    ADD COLUMN submitted_at  timestamptz;

-- A payment or refund already waiting when this runs is queried at once (at
-- the next clock step or sweep): when it entered its state isn't recorded.
-- Only the waits each method has: a card awaiting step up, authorized or in
-- review; an ACH debit processing or succeeded; an ACH refund the PSP
-- accepted, or that succeeded. One that succeeded is rechecked for the
-- default return window, 60 days. On a fresh database there is no clock row
-- yet, and nothing to backfill.
UPDATE payment SET query_due_at = (SELECT now FROM simulated_clock),
                   query_until = CASE WHEN state = 'succeeded'
                                      THEN (SELECT now FROM simulated_clock) + interval '60 days' END
    WHERE (method = 'card' AND state IN ('awaiting_step_up', 'authorized', 'in_review'))
       OR (method = 'ach' AND state IN ('processing', 'succeeded'));

UPDATE refund r SET query_due_at = (SELECT now FROM simulated_clock),
                    query_until = CASE WHEN r.state = 'succeeded'
                                       THEN (SELECT now FROM simulated_clock) + interval '60 days' END
    FROM payment p
    WHERE p.id = r.payment_id AND p.method = 'ach'
      AND ((r.state = 'requested' AND r.psp_reference IS NOT NULL) OR r.state = 'succeeded');

-- What the due job polls.
CREATE INDEX payment_query_due ON payment (query_due_at)
    WHERE state IN ('awaiting_step_up', 'authorized', 'in_review', 'processing', 'succeeded');

CREATE INDEX refund_query_due ON refund (query_due_at)
    WHERE state IN ('requested', 'succeeded');
