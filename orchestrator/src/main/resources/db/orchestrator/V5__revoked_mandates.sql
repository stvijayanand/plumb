-- Revoked mandates (#98): an ACH debit returned or failed with an unauthorized
-- return code (R10, R29: the payer says it never authorized it) revokes the
-- payer's mandate, so no later attempt or new payment debits that bank
-- account token again (design doc section 6). A mandate is the payer's
-- authorization to one merchant, so it is revoked for that merchant only.
-- Once revoked, always: there is no un-revoking in Phase 2. revoked_at is
-- simulated time (ADR 0015).
CREATE TABLE revoked_mandate (
    merchant_id  text        NOT NULL REFERENCES merchant (id),
    psp_token    text        NOT NULL,
    payment_id   uuid        NOT NULL REFERENCES payment (id),
    return_code  text,
    revoked_at   timestamptz NOT NULL,
    PRIMARY KEY (merchant_id, psp_token)
);

GRANT SELECT, INSERT ON revoked_mandate TO plumb_app;
