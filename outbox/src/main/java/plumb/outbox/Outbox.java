package plumb.outbox;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The outbox (ADR 0009): every Java module writes its events here, in the same transaction as the
 * change that caused them. {@link OutboxRelay} sends them to Kafka.
 *
 * <p>An event must be the <b>last write</b> of its transaction: appending locks the aggregate's
 * version row until commit, and the row's id is taken after that lock, so ids for one aggregate
 * follow commit order and the relay keeps per-key order. A caller that appends and then takes
 * other row locks in the same transaction holds the version lock meanwhile, which can deadlock
 * with another transaction doing the same in the other order; Postgres then aborts one of them.
 *
 * <p>{@code occurred_at} is read from the application's {@link Clock}, which is the simulated
 * clock (ADR 0015): the outbox never reads the system clock. {@code traceparent} is left empty
 * until tracing exists. Every payload is validated against the JSON Schema of its type and schema
 * version before it is written (#126).
 */
public class Outbox {

    private final JdbcClient jdbc;
    private final Clock clock;
    private final JsonMapper json;
    private final EventSchemas schemas;

    Outbox(JdbcClient jdbc, Clock clock, JsonMapper json, EventSchemas schemas) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.json = json;
        this.schemas = schemas;
    }

    /** Appends one event: see {@link #append(List)}. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void append(NewEvent event) {
        append(List.of(event));
    }

    /**
     * Appends the events, in order, as the last write of the caller's transaction, which must
     * exist. Each gets its aggregate's next {@code aggregate_version}. The aggregates' version rows
     * are locked in (type, id) order, so two transactions appending for the same aggregates never
     * wait on each other's.
     *
     * <p>Each payload is first checked against the JSON Schema of its type and schema version
     * (#126), before anything is written.
     *
     * @throws InvalidEventException if a payload breaks its schema, or its type and version have
     *     none: a bug, which rolls back the caller's transaction
     * @throws org.springframework.dao.DuplicateKeyException if an event with the same id was
     *     appended before
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void append(List<NewEvent> events) {
        List<String> payloads = new ArrayList<>();
        for (NewEvent event : events) {
            JsonNode payload = json.valueToTree(event.payload());
            schemas.validate(event.type(), event.schemaVersion(), payload);
            payloads.add(json.writeValueAsString(payload));
        }
        Map<Aggregate, Long> counts = new LinkedHashMap<>();
        for (NewEvent event : events) {
            counts.merge(Aggregate.of(event), 1L, Long::sum);
        }
        Map<Aggregate, Long> next = new LinkedHashMap<>();
        counts.keySet().stream()
                .sorted(Aggregate.ORDER)
                .forEach(
                        aggregate -> {
                            long count = counts.get(aggregate);
                            next.put(aggregate, bump(aggregate, count) - count + 1);
                        });
        OffsetDateTime occurredAt = clock.instant().atOffset(ZoneOffset.UTC);
        for (int i = 0; i < events.size(); i++) {
            NewEvent event = events.get(i);
            long version = next.merge(Aggregate.of(event), 1L, Long::sum) - 1;
            jdbc.sql(
                            """
                            INSERT INTO outbox (event_id, topic, type, schema_version,
                                                aggregate_type, aggregate_id, aggregate_version,
                                                occurred_at, payload)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                            """)
                    .params(
                            event.eventId(),
                            event.topic(),
                            event.type(),
                            event.schemaVersion(),
                            event.aggregateType(),
                            event.aggregateId(),
                            version,
                            occurredAt,
                            payloads.get(i))
                    .update();
        }
    }

    /** Adds {@code count} to the aggregate's version, under its row lock: the new version. */
    private long bump(Aggregate aggregate, long count) {
        return jdbc.sql(
                        """
                        INSERT INTO outbox_aggregate (aggregate_type, aggregate_id, version)
                        VALUES (?, ?, ?)
                        ON CONFLICT (aggregate_type, aggregate_id)
                        DO UPDATE SET version = outbox_aggregate.version + EXCLUDED.version
                        RETURNING version
                        """)
                .params(aggregate.type(), aggregate.id(), count)
                .query(Long.class)
                .single();
    }

    /** The event with this id, if it was appended and committed. For tests and debugging. */
    public Optional<OutboxEvent> event(UUID eventId) {
        return jdbc.sql(SELECT + " WHERE event_id = ?").param(eventId).query(this::toEvent).optional();
    }

    /**
     * The aggregate's events, oldest first: in id order, which is also version order. For tests
     * and debugging, so that no test reads the outbox table itself.
     */
    public List<OutboxEvent> events(String aggregateType, String aggregateId) {
        return jdbc.sql(SELECT + " WHERE aggregate_type = ? AND aggregate_id = ? ORDER BY id")
                .params(aggregateType, aggregateId)
                .query(this::toEvent)
                .list();
    }

    private static final String SELECT =
            """
            SELECT id, event_id, topic, type, schema_version, aggregate_type, aggregate_id,
                   aggregate_version, occurred_at, traceparent, payload::text AS payload
            FROM outbox
            """;

    private OutboxEvent toEvent(ResultSet row, int rowNumber) throws SQLException {
        return new OutboxEvent(
                row.getLong("id"),
                row.getObject("event_id", UUID.class),
                row.getString("topic"),
                row.getString("type"),
                row.getInt("schema_version"),
                row.getString("aggregate_type"),
                row.getString("aggregate_id"),
                row.getLong("aggregate_version"),
                row.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                Optional.ofNullable(row.getString("traceparent")),
                json.readTree(row.getString("payload")));
    }

    private record Aggregate(String type, String id) {

        static final Comparator<Aggregate> ORDER =
                Comparator.comparing(Aggregate::type).thenComparing(Aggregate::id);

        static Aggregate of(NewEvent event) {
            return new Aggregate(event.aggregateType(), event.aggregateId());
        }
    }
}
