package plumb.orchestrator;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * The inbox of PSP facts that webhooks delivered (design doc section 3): each stored once per PSP
 * and event id, however often it is delivered, then applied once by the {@link InboxWorker}, which
 * records the outcome in the same transaction as the fact's effect.
 */
@Component
class Inbox {

    /** A stored fact, with how it was applied once it has been. */
    record Stored(long id, PspFact fact, Instant receivedAt, Optional<PspFacts.Outcome> outcome) {}

    private final JdbcClient jdbc;
    private final JsonMapper json;

    Inbox(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** Stores the fact unless the inbox already has it: whether it was new. */
    @Transactional(propagation = Propagation.MANDATORY)
    boolean store(PspFact fact) {
        return jdbc.sql(
                                """
                                INSERT INTO psp_inbox (psp, psp_event_id, type, attempt_id, fact)
                                VALUES (?, ?, ?, ?, CAST(? AS jsonb))
                                ON CONFLICT (psp, psp_event_id) DO NOTHING
                                """)
                        .params(
                                fact.psp(),
                                fact.eventId(),
                                fact.type(),
                                fact.attemptId(),
                                json.writeValueAsString(fact))
                        .update()
                == 1;
    }

    /**
     * Locks the oldest fact not yet applied that no one else has locked, and reads it. Facts other
     * workers hold are skipped, not waited for.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    Optional<Stored> lockNext() {
        return jdbc.sql(
                        SELECT
                                + """
                                WHERE processed_at IS NULL
                                ORDER BY id
                                LIMIT 1
                                FOR UPDATE SKIP LOCKED
                                """)
                .query(this::stored)
                .optional();
    }

    /** Records how the fact was applied: it is never applied again. */
    @Transactional(propagation = Propagation.MANDATORY)
    void processed(long id, PspFacts.Outcome outcome) {
        jdbc.sql("UPDATE psp_inbox SET processed_at = now(), outcome = ? WHERE id = ?")
                .params(outcome.wireName(), id)
                .update();
    }

    /** Which of {@code eventIds}, facts of {@code psp}, the inbox holds. */
    Set<String> holding(String psp, Collection<String> eventIds) {
        if (eventIds.isEmpty()) {
            return Set.of();
        }
        return Set.copyOf(
                jdbc.sql("SELECT psp_event_id FROM psp_inbox WHERE psp = :psp AND psp_event_id IN (:ids)")
                        .param("psp", psp)
                        .param("ids", List.copyOf(eventIds))
                        .query(String.class)
                        .list());
    }

    /** The facts stored for an attempt, in the order they came. For the admin API. */
    List<Stored> facts(String attemptId) {
        return jdbc.sql(SELECT + " WHERE attempt_id = ? ORDER BY id")
                .param(attemptId)
                .query(this::stored)
                .list();
    }

    private static final String SELECT =
            "SELECT id, fact::text AS fact, received_at, outcome FROM psp_inbox ";

    private Stored stored(ResultSet row, int n) throws SQLException {
        String outcome = row.getString("outcome");
        return new Stored(
                row.getLong("id"),
                json.readValue(row.getString("fact"), PspFact.class),
                row.getObject("received_at", OffsetDateTime.class).toInstant(),
                Optional.ofNullable(outcome).map(PspFacts.Outcome::fromWireName));
    }
}
