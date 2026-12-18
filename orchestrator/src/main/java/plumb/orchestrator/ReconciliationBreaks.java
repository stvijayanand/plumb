package plumb.orchestrator;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reconciliation breaks (design doc section 6): a PSP fact that contradicts a payment's history
 * can't be rejected, because the money already moved, and can't be applied either. It is recorded
 * here, nothing else changes, and a person investigates. Each break is published as a {@code
 * break.raised} event on the payment's {@code payments} stream (spec #91, story 54). A fact raises
 * one break however often it arrives. Classification and ticketing come in Phase 5.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ReconciliationBreaks {

    /** The fact fits no transition from the attempt's state, and the attempt was never there. */
    static final String CONTRADICTORY_FACT = "contradictory_fact";

    private static final Logger log = LoggerFactory.getLogger(ReconciliationBreaks.class);

    private final JdbcClient jdbc;
    private final Payments payments;
    private final Clock clock;
    private final JsonMapper json;

    ReconciliationBreaks(JdbcClient jdbc, Payments payments, Clock clock, JsonMapper json) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.clock = clock;
        this.json = json;
    }

    /**
     * Raises a break for {@code fact}, which contradicts {@code attempt} as it stands, unless the
     * fact has raised one already. The caller holds the payment's row lock.
     */
    void raise(String kind, PspFact fact, Payments.Attempt attempt) {
        UUID id =
                UUID.nameUUIDFromBytes(
                        ("break:" + fact.psp() + ":" + fact.eventId()).getBytes(StandardCharsets.UTF_8));
        Instant raisedAt = clock.instant();
        int inserted =
                jdbc.sql(
                                """
                                INSERT INTO reconciliation_break
                                    (id, kind, payment_id, psp, psp_event_id, fact, raised_at)
                                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?)
                                ON CONFLICT (psp, psp_event_id) DO NOTHING
                                """)
                        .params(
                                id,
                                kind,
                                attempt.paymentId(),
                                fact.psp(),
                                fact.eventId(),
                                json.writeValueAsString(fact),
                                raisedAt.atOffset(ZoneOffset.UTC))
                        .update();
        if (inserted == 0) {
            return;
        }
        log.warn(
                "Reconciliation break {} ({}) on payment {}: PSP fact {} {} {} doesn't fit attempt {} in {}",
                id,
                kind,
                attempt.paymentId(),
                fact.psp(),
                fact.eventId(),
                fact.type(),
                attempt.id(),
                attempt.state());
        payments.breakRaised(
                attempt.paymentId(), new PaymentChanges.RaisedBreak(id, kind, attempt, fact, raisedAt));
    }
}
