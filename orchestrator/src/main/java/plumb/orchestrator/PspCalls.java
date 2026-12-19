package plumb.orchestrator;

import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The PSP call an attempt's state asks for, and what its answer does to the attempt: one step every
 * path shares, whether a request makes the call (create, void, cancel, a review decision), the
 * capture worker, or the {@link Sweeper}.
 *
 * <p>The call is chosen by the attempt's state alone, in flight or unknown: <i>authorizing</i> and
 * <i>authorization unknown</i> authorize, <i>submitting</i> and <i>submit unknown</i> submit, and so
 * on. Its PSP key is always {@code <attempt id>:<operation>}, so a resend, after a crash, a timeout or
 * a takeover, reuses the key, and executes at most once at the PSP. No path ever sends a new key.
 *
 * <p>Applying the answer: a fact goes through the apply-PSP-fact function; payer authentication to
 * do waits <i>awaiting step up</i>; an answer that doesn't say what happened ({@link
 * PspResult.Unknown}) moves the attempt from its in-flight state to that state's unknown-outcome
 * twin, if the attempt is still in the state the call was sent from; an ACH cancel too late to act
 * on goes back to <i>processing</i>. Each of these leaves an attempt a fact has already moved on
 * where the fact put it.
 */
@Component
class PspCalls {

    private static final Logger log = LoggerFactory.getLogger(PspCalls.class);

    private final Payments payments;
    private final PspFacts facts;
    private final PspGateway psps;
    private final OrchestratorProperties properties;

    PspCalls(Payments payments, PspFacts facts, PspGateway psps, OrchestratorProperties properties) {
        this.payments = payments;
        this.facts = facts;
        this.psps = psps;
        this.properties = properties;
    }

    /**
     * Sends the PSP call the attempt's state asks for, with its PSP key, and answers what the PSP
     * did; or makes none, if the state asks for none. Holds no transaction or lock.
     *
     * <p>A {@link PspResult.NotExecutedRetry} is resent with the same key after the wait the PSP
     * asks for, as long as that resend starts within the PSP timeout of the first send (failure-mode
     * rule 4); past that, the last {@code NotExecutedRetry} is the answer, and the attempt stays in
     * flight for the sweeper.
     */
    Optional<PspResult> send(Payments.Payment payment, Payments.Attempt attempt) {
        long deadline = System.nanoTime() + properties.pspTimeout().toNanos();
        Optional<PspResult> result = sendOnce(payment, attempt);
        while (result.isPresent() && result.get() instanceof PspResult.NotExecutedRetry retry) {
            long resendAt = System.nanoTime() + retry.after().toNanos();
            if (resendAt - deadline > 0) {
                log.warn("PSP call for attempt {} not executed within the PSP timeout; left in flight", attempt.id());
                break;
            }
            try {
                Thread.sleep(retry.after());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            result = sendOnce(payment, attempt);
        }
        return result;
    }

    private Optional<PspResult> sendOnce(Payments.Payment payment, Payments.Attempt attempt) {
        String psp = attempt.psp();
        String attemptId = attempt.id().toString();
        return Optional.ofNullable(
                switch (attempt.state()) {
                    case AUTHORIZING, AUTHORIZATION_UNKNOWN ->
                            psps.authorize(psp, attemptId, payment.amount(), payment.pspToken(), attempt.stepsUp());
                    case SUBMITTING, SUBMIT_UNKNOWN ->
                            psps.submitAch(psp, attemptId, payment.amount(), payment.pspToken());
                    case CAPTURING, CAPTURE_UNKNOWN -> psps.capture(psp, attemptId, attempt.authorizedAmount());
                    case VOIDING, VOID_UNKNOWN -> psps.voidAuthorization(psp, attemptId);
                    case CANCELING, CANCEL_UNKNOWN -> psps.cancelAch(psp, attemptId);
                    default -> null;
                });
    }

    /**
     * The status query for the attempt: {@link PspResult.Found}, {@link PspResult.NoRecord} or
     * {@link PspResult.Unknown}. Holds no transaction or lock.
     */
    PspResult query(Payments.Attempt attempt) {
        return psps.queryPayment(attempt.psp(), attempt.id().toString());
    }

    /**
     * Applies the answer to a call sent for {@code sent}, the attempt as it stood then, under the
     * payment's row lock.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void apply(Payments.Attempt sent, PspResult result) {
        switch (result) {
            case PspResult.Completed completed -> facts.apply(completed.fact());
            case PspResult.Pending pending -> facts.apply(pending.fact());
            case PspResult.ActionRequired action -> {
                Payments.Attempt current = lock(sent);
                if (current.state() == State.AUTHORIZING || current.state() == State.AUTHORIZATION_UNKNOWN) {
                    payments.transition(current, State.AWAITING_STEP_UP);
                }
            }
            case PspResult.Unknown unknown -> {
                // Only the state the call was sent from: a fact may have moved the attempt on to
                // another call's in-flight state meanwhile (authorized, then capturing).
                Payments.Attempt current = lock(sent);
                Optional<State> twin = sent.state().unknownTwin();
                if (twin.isPresent() && current.state() == sent.state()) {
                    log.warn("PSP call for attempt {} answered {}; its outcome is unknown", sent.id(), unknown);
                    payments.transition(current, twin.get());
                }
            }
            case PspResult.Rejected rejected when PspGateway.TOO_LATE_TO_CANCEL.equals(rejected.reason()) -> {
                Payments.Attempt current = lock(sent);
                if (current.state() == State.CANCELING || current.state() == State.CANCEL_UNKNOWN) {
                    payments.transition(current, State.PROCESSING);
                }
            }
            default ->
                    log.warn(
                            "PSP call for attempt {} in {} answered {}; left as it is",
                            sent.id(),
                            sent.state().wireName(),
                            result);
        }
    }

    private Payments.Attempt lock(Payments.Attempt sent) {
        return payments.lockByAttempt(sent.id()).orElseThrow();
    }
}
