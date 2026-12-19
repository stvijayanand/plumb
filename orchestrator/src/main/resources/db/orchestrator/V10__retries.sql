-- Attempts and automatic retries (#103, design doc section 6).
--
-- retry_at is when a payment in retry_scheduled opens its next attempt, on the
-- simulated clock: a card soft decline one business day later, an ACH R01
-- reinitiation two. It is cleared when the attempt opens or the retry stops.
--
-- uncounted_at is when an attempt closed uncounted, on the simulated clock: a
-- payment left in created that long ago with no attempt open is canceled.
ALTER TABLE payment
    ADD COLUMN retry_at timestamptz;

ALTER TABLE attempt
    ADD COLUMN uncounted_at timestamptz;

-- What the retry job polls.
CREATE INDEX payment_retry_due ON payment (retry_at)
    WHERE state = 'retry_scheduled';
