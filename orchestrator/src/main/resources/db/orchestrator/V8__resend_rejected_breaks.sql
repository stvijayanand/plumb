-- A resend the PSP rejects (#101): the sweeper resends a stuck payment's PSP
-- call with the same key, and the PSP may answer with a rejection it stored
-- the first time (a cancel refused because the debit failed, a capture of an
-- expired authorization). Every later resend gets the same answer, so the
-- sweeper raises one reconciliation break and stops taking the payment up
-- while it stays in that state. A PSP fact that moves the payment on lets the
-- sweeper take it up again.
--
-- Such a break has no PSP fact: psp_answer holds the PSP's rejection instead.
ALTER TABLE reconciliation_break
    DROP CONSTRAINT reconciliation_break_kind_check,
    ADD CONSTRAINT reconciliation_break_kind_check
        CHECK (kind IN ('contradictory_fact', 'resend_rejected')),
    ALTER COLUMN psp_event_id DROP NOT NULL,
    ALTER COLUMN fact DROP NOT NULL,
    ADD COLUMN psp_answer text,
    ADD CONSTRAINT reconciliation_break_fact_or_answer
        CHECK ((kind = 'resend_rejected') = (psp_event_id IS NULL AND fact IS NULL AND psp_answer IS NOT NULL));

-- The state the sweeper stopped taking the payment up in, after a break; it
-- takes the payment up again once its state is another.
ALTER TABLE payment
    ADD COLUMN sweep_stopped_in text;
