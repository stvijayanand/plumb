/**
 * The transactional outbox (ADR 0009): every Java module writes its events here, as the last
 * write of the transaction that caused them. Built under #92; the relay to Kafka is a later spec.
 *
 * <p>Callers import {@link plumb.outbox.OutboxConfiguration} and append through {@link
 * plumb.outbox.Outbox}, inside their own transaction. The schema lives in the Flyway migrations
 * under {@code db/outbox}, with their own history table.
 */
package plumb.outbox;
