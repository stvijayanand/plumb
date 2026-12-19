package plumb.orchestrator;

import java.time.Instant;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * What a failed attempt does to its payment (design doc section 6): a failure that may be tried
 * again (a card soft decline, an ACH R01) schedules a retry, on the simulated clock, if the payment
 * has counted attempts left; anything else, or a payment out of attempts, fails it. Only attempts
 * that count toward the cap are counted ({@link Payments.Attempt#counted}), never the attempt
 * number: an uncounted attempt still takes a number. The caller holds the payment's row lock.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class Retries {

    private final Payments payments;
    private final SimulatedClock clock;
    private final OrchestratorProperties properties;

    Retries(Payments payments, SimulatedClock clock, OrchestratorProperties properties) {
        this.payments = payments;
        this.clock = clock;
        this.properties = properties;
    }

    /** The attempt failed now, on the simulated clock: see {@link #failed(Payments.Attempt, boolean, Instant)}. */
    void failed(Payments.Attempt attempt, boolean retryable) {
        failed(attempt, retryable, clock.instant());
    }

    /**
     * The attempt failed at {@code at}: <i>retry scheduled</i> the method's delay in business days
     * later, if {@code retryable} and the payment has counted attempts left, the one that
     * just failed included; else
     * <i>failed</i>. Nothing posts either way.
     */
    void failed(Payments.Attempt attempt, boolean retryable, Instant at) {
        Payments.Payment payment = payments.payment(attempt.paymentId()).orElseThrow();
        if (retryable && payments.countedAttempts(payment.id()) < OrchestratorProperties.Retries.MAX_COUNTED_ATTEMPTS) {
            int delay = properties.retries().delay(payment.method());
            payments.scheduleRetry(attempt, BusinessDays.plus(at, delay));
        } else {
            payments.transition(attempt, State.FAILED);
        }
    }
}
