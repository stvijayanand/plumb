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
 * one break however often it arrives. So does a PSP call the sweeper resends and the PSP rejects
 * (#101), however often it is resent. Classification and ticketing come in Phase 5.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ReconciliationBreaks {

    /** The fact fits no transition from the attempt's state, and the attempt was never there. */
    static final String CONTRADICTORY_FACT = "contradictory_fact";

    /**
     * The PSP rejected the sweeper's resend of a stuck payment's call, an answer every later
     * resend with the same key gets too. There is no fact: the break names the PSP's answer.
     */
    static final String RESEND_REJECTED = "resend_rejected";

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
                attempt.paymentId(), new PaymentChanges.RaisedBreak(id, kind, attempt, fact, null, raisedAt));
    }

    /**
     * Raises a {@value #RESEND_REJECTED} break: the PSP answered {@code pspAnswer} to a resend of
     * the call {@code attempt}'s state asks for. Once per attempt and state. The caller holds the
     * payment's row lock.
     */
    void raiseResendRejected(Payments.Attempt attempt, String pspAnswer) {
        UUID id =
                UUID.nameUUIDFromBytes(
                        ("break:resend:" + attempt.id() + ":" + attempt.state().wireName())
                                .getBytes(StandardCharsets.UTF_8));
        Instant raisedAt = clock.instant();
        int inserted =
                jdbc.sql(
                                """
                                INSERT INTO reconciliation_break
                                    (id, kind, payment_id, psp, psp_answer, raised_at)
                                VALUES (?, ?, ?, ?, ?, ?)
                                ON CONFLICT (id) DO NOTHING
                                """)
                        .params(
                                id,
                                RESEND_REJECTED,
                                attempt.paymentId(),
                                attempt.psp(),
                                pspAnswer,
                                raisedAt.atOffset(ZoneOffset.UTC))
                        .update();
        if (inserted == 0) {
            return;
        }
        log.warn(
                "Reconciliation break {} ({}) on payment {}: {} rejected the resend for attempt {} in {}: {}",
                id,
                RESEND_REJECTED,
                attempt.paymentId(),
                attempt.psp(),
                attempt.id(),
                attempt.state(),
                pspAnswer);
        payments.breakRaised(
                attempt.paymentId(),
                new PaymentChanges.RaisedBreak(id, RESEND_REJECTED, attempt, null, pspAnswer, raisedAt));
    }
}
