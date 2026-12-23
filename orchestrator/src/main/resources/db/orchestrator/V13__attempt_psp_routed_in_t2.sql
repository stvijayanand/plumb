-- The router picks an attempt's PSP in T2, after its risk check (#136), so an
-- attempt has none until then, and none at all if it ends at risk (declined,
-- or RISK_UNAVAILABLE) or fails on a revoked mandate before submit: it made no
-- PSP call. Every attempt before this ran was routed when it was opened.
ALTER TABLE attempt
    ALTER COLUMN psp DROP NOT NULL;
