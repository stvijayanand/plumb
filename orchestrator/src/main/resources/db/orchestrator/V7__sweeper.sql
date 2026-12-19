-- The sweeper (#101): it resumes every payment stuck longer than the
-- idempotency lock, on the wall clock, without waiting for the client.
--
-- updated_at is when the payment last changed (any change to it or its
-- attempts, which raises its version), wall-clock time. swept_at is when the
-- sweeper last took it up, so a payment it couldn't resolve waits another
-- lock's length before it is taken up again.
ALTER TABLE payment
    ADD COLUMN updated_at timestamptz NOT NULL DEFAULT now(),
    ADD COLUMN swept_at   timestamptz;

-- What the sweeper polls: payments waiting on Plumb's next move.
CREATE INDEX payment_to_sweep ON payment (updated_at)
    WHERE state IN ('created', 'authorizing', 'authorization_unknown',
                    'capturing', 'capture_unknown', 'voiding', 'void_unknown',
                    'submitting', 'submit_unknown', 'canceling', 'cancel_unknown');
