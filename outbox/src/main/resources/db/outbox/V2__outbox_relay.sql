-- The outbox relay (ADR 0009, #125) connects as its own role, plumb_relay
-- (infra/postgres/init/01-roles.sql). It reads unpublished rows, locking them
-- with FOR UPDATE SKIP LOCKED, and marks each one published once Kafka has
-- acknowledged it: SELECT, and UPDATE of published_at alone, which is also what
-- FOR UPDATE needs. The app role keeps SELECT, INSERT: it appends, never
-- publishes. The purge's DELETE comes with the purge.

GRANT SELECT, UPDATE (published_at) ON outbox TO plumb_relay;
