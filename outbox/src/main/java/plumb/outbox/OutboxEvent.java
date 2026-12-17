package plumb.outbox;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * An event as the outbox holds it, with its whole envelope (ADR 0009).
 *
 * @param id the outbox row's id: the relay sends rows in id order
 * @param aggregateVersion one more than the aggregate's previous event's, starting at 1, so a
 *     consumer can detect a gap or a stale event
 * @param occurredAt on the simulated clock (ADR 0015)
 * @param traceparent the W3C trace context of the work that wrote it, if any
 */
public record OutboxEvent(
        long id,
        UUID eventId,
        String topic,
        String type,
        int schemaVersion,
        String aggregateType,
        String aggregateId,
        long aggregateVersion,
        Instant occurredAt,
        Optional<String> traceparent,
        JsonNode payload) {

    /** The event's Kafka key: its aggregate id. */
    public String key() {
        return aggregateId;
    }
}
