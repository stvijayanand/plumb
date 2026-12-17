package plumb.outbox;

import java.util.Objects;
import java.util.UUID;

/**
 * An event about to be appended to the outbox (ADR 0009). The outbox adds the rest of the
 * envelope: {@code aggregate_version}, {@code occurred_at} and {@code traceparent}.
 *
 * @param eventId derived from the business event, so a redrive or a resend produces the same id
 * @param topic the Kafka topic the relay sends it to, e.g. {@code ledger.entries}
 * @param type what happened, e.g. {@code ledger.entry_recorded}
 * @param schemaVersion the major version of the payload's schema
 * @param aggregateType the kind of thing the event is about, e.g. {@code payment}
 * @param aggregateId which one; also the event's Kafka key, so events for one aggregate keep
 *     their order
 * @param payload serialized to JSON with snake_case property names: a record, a map or a list
 */
public record NewEvent(
        UUID eventId,
        String topic,
        String type,
        int schemaVersion,
        String aggregateType,
        String aggregateId,
        Object payload) {

    public NewEvent {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(aggregateType, "aggregateType");
        Objects.requireNonNull(aggregateId, "aggregateId");
        Objects.requireNonNull(payload, "payload");
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be 1 or more: " + schemaVersion);
        }
    }
}
