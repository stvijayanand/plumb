-- The optional payer and payment-method objects a merchant sends with a payment (#151), kept as
-- sent. Null for a payment created without them, and for one created before this migration.
ALTER TABLE payment
    ADD COLUMN payer jsonb,
    ADD COLUMN payment_method jsonb;
