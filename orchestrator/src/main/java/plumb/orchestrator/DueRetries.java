package plumb.orchestrator;

import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Scheduled retries falling due, one of the {@link DueJobs}: every payment whose automatic retry is
 * due opens its next attempt and goes on as a new payment would (design doc section 6). In one transaction, under
 * the payment's row lock, it goes back to <i>created</i> with a new attempt; then the attempt is
 * scored afresh ({@link AttemptRisk}) and, if its risk outcome asks for one, the PSP call is made
 * with the new attempt's own PSP keys, and its answer applied.
 *
 * <p>An ACH payment whose mandate the merchant has had revoked since is not reinitiated: it fails
 * instead, with no new attempt. An attempt that closes uncounted (the risk fallback declined it)
 * doesn't use up the payment's attempts, and with no client to retry it the retry is scheduled
 * again, the method's delay later, rather than leaving the payment in <i>created</i>. If the job stops after the attempt opens, the {@link Sweeper}
 * resumes the payment, as it does any attempt open in <i>created</i>. Safe to run again at the same
 * time: a payment no longer <i>retry scheduled</i> is left as it is.
 */
@Component
class DueRetries {

    private static final Logger log = LoggerFactory.getLogger(DueRetries.class);

    private final TransactionTemplate transactions;
    private final Payments payments;
    private final RevokedMandates mandates;
    private final AttemptRisk attemptRisk;
    private final PspCalls pspCalls;
    private final SimulatedClock clock;
    private final OrchestratorProperties properties;

    DueRetries(
            TransactionTemplate transactions,
            Payments payments,
            RevokedMandates mandates,
            AttemptRisk attemptRisk,
            PspCalls pspCalls,
            SimulatedClock clock,
            OrchestratorProperties properties) {
        this.transactions = transactions;
        this.payments = payments;
        this.mandates = mandates;
        this.attemptRisk = attemptRisk;
        this.pspCalls = pspCalls;
        this.clock = clock;
        this.properties = properties;
    }

    /** Opens the next attempt of every payment whose retry is due at {@code now}. */
    void runAt(Instant now) {
        for (UUID paymentId : payments.retriesDue(now)) {
            try {
                retry(paymentId);
            } catch (RuntimeException e) {
                // A Postgres stall, say: the payment's retry is still due at the next step, or the
                // sweeper resumes its open attempt.
                log.warn("Retry of payment {} did not finish; it is picked up again later", paymentId, e);
            }
        }
    }

    private void retry(UUID paymentId) {
        boolean opened =
                transactions.execute(
                        status -> {
                            Payments.Payment payment = payments.lock(paymentId);
                            if (payment.state() != State.RETRY_SCHEDULED) {
                                return false;
                            }
                            if (mandates.blockSubmit(payment)) {
                                // A revoked mandate blocks another attempt.
                                payments.stopRetrying(paymentId);
                                return false;
                            }
                            payments.openScheduledAttempt(paymentId, properties.pspFor(payment.method()));
                            return true;
                        });
        if (!opened) {
            return;
        }
        AttemptRisk.BeforePsp ready = attemptRisk.decide(paymentId);
        Payments.Attempt attempt = ready.attempt();
        if (!attempt.counted()) {
            transactions.executeWithoutResult(status -> scheduleAgain(attempt));
            return;
        }
        pspCalls.send(ready.payment(), attempt)
                .ifPresent(result -> transactions.executeWithoutResult(status -> pspCalls.apply(attempt, result)));
    }

    /**
     * The new attempt closed uncounted: the retry is scheduled again, the method's delay after now,
     * unless the payment has moved on meanwhile.
     */
    private void scheduleAgain(Payments.Attempt uncounted) {
        Payments.Payment payment = payments.lock(uncounted.paymentId());
        if (payment.state() != State.CREATED
                || !payments.currentAttempt(payment.id()).id().equals(uncounted.id())) {
            return;
        }
        log.info("Retry attempt {} closed uncounted; payment {} retries again later", uncounted.id(), payment.id());
        payments.rescheduleRetry(
                payment.id(),
                BusinessDays.plus(clock.instant(), properties.retries().delay(payment.method())));
    }
}
