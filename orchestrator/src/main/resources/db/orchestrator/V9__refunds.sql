-- Refunds (#102): money going back to the payer for a captured card payment
-- or a succeeded ACH payment, each its own record (design doc section 6). A
-- refund is requested, then succeeded or failed; its PSP call's outcome can
-- be unknown (refund_unknown), which a PSP fact, a status query or a resend
-- with the same PSP key, <refund id>:refund, resolves. A succeeded refund
-- can still fail later.
--
-- A refund is made against the attempt that captured the payment, and under
-- the payment's row lock. psp_reference is set by the PSP's first fact for
-- it: an ACH refund the PSP has accepted waits in requested with one, for
-- its success. posted says the ledger recorded it (on refund succeeded); a
-- refund that fails after that stays posted, and still counts against what
-- can be refunded. UNIQUE (payment_id, idempotency_key) is the permanent
-- backstop to the 7-day idempotency records, as on payment. updated_at and
-- swept_at are for the sweeper, as on payment.
CREATE TABLE refund (
    id               uuid        PRIMARY KEY,
    payment_id       uuid        NOT NULL REFERENCES payment (id),
    attempt_id       uuid        NOT NULL REFERENCES attempt (id),
    idempotency_key  text        NOT NULL,
    amount           bigint      NOT NULL CHECK (amount > 0),
    state            text        NOT NULL
        CHECK (state IN ('requested', 'refund_unknown', 'succeeded', 'failed')),
    psp_reference    text,
    posted           boolean     NOT NULL DEFAULT false,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    swept_at         timestamptz,
    UNIQUE (payment_id, idempotency_key)
);

CREATE INDEX refund_payment ON refund (payment_id);

-- What the sweeper polls: refunds waiting on Plumb's next move, their PSP
-- call not yet answered or its outcome unknown.
CREATE INDEX refund_to_sweep ON refund (updated_at)
    WHERE state = 'refund_unknown' OR (state = 'requested' AND psp_reference IS NULL);

GRANT SELECT, INSERT, UPDATE ON refund TO plumb_app;

-- Two more kinds of reconciliation break (design doc section 6): a refund
-- that failed after it succeeded (it posted, and now the PSP says the money
-- never reached the payer), and a payer paid twice (a payer ACH return of a
-- payment already refunded in full). Both name the refund.
ALTER TABLE reconciliation_break
    DROP CONSTRAINT reconciliation_break_kind_check,
    ADD CONSTRAINT reconciliation_break_kind_check
        CHECK (kind IN ('contradictory_fact', 'resend_rejected',
                        'refund_failed_after_success', 'payer_paid_twice')),
    ADD COLUMN refund_id uuid REFERENCES refund (id);
