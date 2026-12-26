package plumb.orchestrator;

import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The PSP call an attempt's state asks for, and what its answer does to the attempt: one step every
 * path shares, whether a request makes the call (create, void, cancel, a review decision), the
 * capture worker, or the {@link Sweeper}; and the same for a refund's call (#102), keyed {@code
 * <refund id>:refund}.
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
 * on goes back to <i>processing</i>; a declined authorize schedules a retry if the decline is soft
 * and the payment has counted attempts left, and otherwise fails it ({@link Retries}). Each of these leaves an attempt a fact has already moved on
 * where the fact put it.
 *
 * <p>Every PSP call made here, the sweeper's queries and every resend included, reports its result
 * to its PSP's circuit breaker ({@link PspCircuits}). None asks the breaker first: a call on an
 * existing attempt goes to that attempt's PSP whatever its circuit state.
 */
@Component
class PspCalls {

    private static final Logger log = LoggerFactory.getLogger(PspCalls.class);

    private final Payments payments;
    private final Refunds refunds;
    private final PspFacts facts;
    private final PspGateway psps;
    private final Retries retries;
    private final PspCircuits circuits;
    private final OrchestratorProperties properties;

    PspCalls(
            Payments payments,
            Refunds refunds,
            PspFacts facts,
            PspGateway psps,
            CreateLatency createLatency,
            Retries retries,
            PspCircuits circuits,
            OrchestratorProperties properties) {
        this.payments = payments;
        this.refunds = refunds;
        this.facts = facts;
        this.psps = createLatency.timed(psps);
        this.retries = retries;
        this.circuits = circuits;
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
        return withResends(
                "attempt " + attempt.id(), attempt.psp(), () -> sendOnce(payment, attempt));
    }

    /**
     * Sends the refund's PSP call, keyed {@code <refund id>:refund}, if its state asks for one
     * (<i>requested</i> or <i>refund unknown</i>), resending a {@link PspResult.NotExecutedRetry}
     * as {@link #send} does. Holds no transaction or lock.
     */
    Optional<PspResult> send(Refunds.Refund refund) {
        if (!refund.state().inFlight()) {
            return Optional.empty();
        }
        Payments.Attempt attempt = payments.attempt(refund.attemptId()).orElseThrow();
        return withResends(
                "refund " + refund.id(),
                attempt.psp(),
                () ->
                        Optional.of(
                                psps.refund(
                                        attempt.psp(),
                                        refund.id().toString(),
                                        attempt.id().toString(),
                                        refund.amount())));
    }

    private Optional<PspResult> withResends(String what, String psp, Supplier<Optional<PspResult>> sendOnce) {
        Supplier<Optional<PspResult>> reported =
                () -> {
                    Optional<PspResult> answer = sendOnce.get();
                    return answer.map(r -> reported(psp, r));
                };
        long deadline = System.nanoTime() + properties.pspTimeout().toNanos();
        Optional<PspResult> result = reported.get();
        while (result.isPresent() && result.get() instanceof PspResult.NotExecutedRetry retry) {
            long resendAt = System.nanoTime() + retry.after().toNanos();
            if (resendAt - deadline > 0) {
                log.warn("PSP call for {} not executed within the PSP timeout; left in flight", what);
                break;
            }
            try {
                Thread.sleep(retry.after());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            result = reported.get();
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
        return reported(attempt.psp(), psps.queryPayment(attempt.psp(), attempt.id().toString()));
    }

    /**
     * The refund status query: {@link PspResult.Found}, {@link PspResult.NoRecord} or {@link
     * PspResult.Unknown}. Holds no transaction or lock.
     */
    PspResult query(Refunds.Refund refund) {
        Payments.Attempt attempt = payments.attempt(refund.attemptId()).orElseThrow();
        return reported(attempt.psp(), psps.queryRefund(attempt.psp(), refund.id().toString()));
    }

    /** Feeds the PSP's circuit breaker the call's result (#137), and gives it back. */
    private PspResult reported(String psp, PspResult result) {
        circuits.report(psp, result);
        return result;
    }

    /**
     * Applies the answer to the refund call sent for {@code sent}, the refund as it stood then,
     * under the payment's row lock. A fact goes through the apply-PSP-fact function. No answer that
     * says what happened moves it to <i>refund unknown</i>, if it is still in the state the call was
     * sent from. A rejection or a decline means the PSP refunded nothing: the refund <i>failed</i>,
     * and nothing posts.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void apply(Refunds.Refund sent, PspResult result) {
        switch (result) {
            case PspResult.Completed completed -> facts.apply(completed.fact());
            case PspResult.Pending pending -> facts.apply(pending.fact());
            case PspResult.Unknown unknown -> {
                Refunds.Refund current = refunds.lock(sent.id()).orElseThrow();
                if (current.state() == RefundState.REQUESTED && sent.state() == RefundState.REQUESTED) {
                    log.warn("PSP refund {} answered {}; its outcome is unknown", sent.id(), unknown);
                    refunds.transition(current, RefundState.REFUND_UNKNOWN);
                }
            }
            case PspResult.Rejected r -> fail(sent, result);
            case PspResult.Declined d -> fail(sent, result);
            default -> log.warn("PSP refund {} in {} answered {}; left as it is", sent.id(), sent.state().wireName(), result);
        }
    }

    private void fail(Refunds.Refund sent, PspResult result) {
        Refunds.Refund current = refunds.lock(sent.id()).orElseThrow();
        if (current.state().inFlight()) {
            log.warn("PSP refund {} answered {}; it failed, and nothing posts", sent.id(), result);
            refunds.transition(current, RefundState.FAILED);
        }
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
            case PspResult.Declined declined -> {
                // The PSP declined the authorize: a soft decline is tried again on a new attempt,
                // within the cap; a hard one fails the payment. Nothing was authorized.
                Payments.Attempt current = lock(sent);
                if (current.state() == State.AUTHORIZING || current.state() == State.AUTHORIZATION_UNKNOWN) {
                    log.info(
                            "PSP declined attempt {} ({}, {})",
                            sent.id(),
                            declined.soft() ? "soft" : "hard",
                            declined.pspCode());
                    retries.failed(current, declined.soft());
                } else {
                    log.warn(
                            "PSP declined attempt {} in {}; left as it is",
                            sent.id(),
                            current.state().wireName());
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
