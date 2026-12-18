-- The risk fallback and attempts that don't count (#99, ADR 0012).
--
-- risk_reason says why a fallback was used: RISK_TIMEOUT, RISK_ERROR or
-- RISK_CIRCUIT_OPEN. It is set with the rest of the risk outcome, in T2, and
-- never changes.
--
-- uncounted_reason marks an attempt that closed without counting toward the
-- payment's cap of 3 attempts: RISK_UNAVAILABLE (the fallback declined it) or,
-- once routing exists, PSP_UNAVAILABLE. Such an attempt made no PSP call; the
-- payment stays in created, and the next attempt opens on the same payment.
ALTER TABLE attempt
    ADD COLUMN risk_reason      text,
    ADD COLUMN uncounted_reason text
        CHECK (uncounted_reason IN ('RISK_UNAVAILABLE', 'PSP_UNAVAILABLE'));
