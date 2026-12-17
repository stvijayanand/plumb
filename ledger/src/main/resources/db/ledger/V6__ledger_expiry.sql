-- Authorization expiry (ADR 0004, #73). The expiry job finds the open pending
-- entries whose expires_at is before the instant it is given. Only pending
-- entries carry expires_at, so the index holds them alone; whether one is
-- still open is answered by UNIQUE (pending_entry_id)'s index.

CREATE INDEX ledger_entry_expires_at ON ledger_entry (expires_at)
    WHERE expires_at IS NOT NULL;
