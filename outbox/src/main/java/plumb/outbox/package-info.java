/**
 * The transactional outbox (ADR 0009): every Java module writes its events here, as the last
 * write of the transaction that caused them. Built under #92, with schema validation (#126) and the
 * relay to Kafka (#125), its purge and its lag metric (#129).
 *
 * <p>Callers import {@link plumb.outbox.OutboxConfiguration} and append through {@link
 * plumb.outbox.Outbox}, inside their own transaction; every payload must match the JSON Schema of
 * its type and version, in {@code schemas/events} at the repository root. An application that
 * publishes the outbox imports {@link plumb.outbox.OutboxRelayConfiguration} as well, and runs
 * {@link plumb.outbox.OutboxRelay} as a scheduled worker, with {@link plumb.outbox.OutboxPurge},
 * which purges published rows after its purge age (7 days by default), and the relay lag gauge,
 * {@code outbox.oldest_unpublished_age} (#129). The table lives in the Flyway migrations under
 * {@code db/outbox}, with their own history table.
 */
package plumb.outbox;
