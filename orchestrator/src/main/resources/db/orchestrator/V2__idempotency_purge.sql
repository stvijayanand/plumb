-- The 7-day purge of API idempotency records (ADR 0007, #94). Records are
-- purged by when they were made; a create replayed after that is answered from
-- payment's permanent UNIQUE (merchant_id, idempotency_key).
CREATE INDEX idempotency_record_created_at ON idempotency_record (created_at);

GRANT DELETE ON idempotency_record TO plumb_app;
