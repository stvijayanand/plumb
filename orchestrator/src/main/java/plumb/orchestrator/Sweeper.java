package plumb.orchestrator;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The sweeper (design doc section 11, rule 9): resumes every payment stuck longer than the 30 s
 * idempotency lock, on the wall clock, so payments resolve without waiting for the client. A
 * payment is stuck when it waits on Plumb's next move: an attempt open in <i>created</i>, a PSP
 * call in flight, or a call's outcome unknown. It picks one at a time with {@code SKIP LOCKED},
 * marks it swept, and lets go of its row before any risk or PSP call; a payment it couldn't resolve
 * waits another lock's length.
 *
 * <ul>
 *   <li>An attempt open in <i>created</i>, with no risk outcome (a crash during the risk call, a
 *       stall in T2): it asks the risk service again with the same attempt id, commits the outcome
 *       (T2), and makes the PSP call it leads to, if any. A fallback that declines closes the
 *       attempt uncounted, and the payment waits in <i>created</i> for the client's retry.
 *   <li>An outcome unknown: it queries the PSP. No record means the call never ran: back to the
 *       in-flight state, and the call is sent with the same PSP key. A record means it ran: the
 *       same key is resent, and the PSP answers with what it did the first time. No answer leaves
 *       the payment for the next sweep.
 *   <li>A call in flight (a crash between T2 and the PSP call, a T3 that never committed, a
 *       {@code NotExecutedRetry} that ran out of time): the call is resent with the same PSP key.
 * </ul>
 *
 * <p>The answer is applied as a request's T3 applies it ({@link PspCalls}). An answer a resend can
 * never change, a rejection the PSP stored (a cancel refused because the debit failed, a capture
 * of an expired authorization), raises one reconciliation break, and the sweeper stops taking the
 * payment up while it stays in that state, so it never resends every lock's length forever; a PSP
 * fact that moves the payment on lets it take the payment up again. A decline stops it the same
 * way, without a break. Idempotency records are
 * not swept: a client replay builds its response from the payment as the sweeper left it.
 *
 * <p>Refunds (#102) are swept the same way: one stuck <i>requested</i> before the PSP answered it
 * is resent with its PSP key, {@code <refund id>:refund}, and one in <i>refund unknown</i> is
 * queried first. A refund the PSP rejects has refunded nothing, so it fails, with no break.
 *
 * <p>A payment left in <i>created</i> after an uncounted attempt, with no retry from the client
 * for {@code plumb.orchestrator.retries.abandoned-after} (7 days) on the simulated clock, is
 * canceled (#103): only the payment moves, to <i>canceled</i>, and nothing posts. Since that time
 * passes only when the clock moves, this runs as one of the {@link DueJobs}, at each clock step.
 *
 * <p>The sweeper can be paused, like the capture worker, for tests and game days.
 */
@Component
class Sweeper implements SchedulingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(Sweeper.class);

    private final TransactionTemplate transactions;
    private final Payments payments;
    private final Refunds refunds;
    private final PspCalls pspCalls;
    private final AttemptRisk attemptRisk;
    private final ReconciliationBreaks breaks;
    private final OrchestratorProperties properties;

    /** Held for each run, so runs never overlap and {@link #pause} can wait for one to finish. */
    private final ReentrantLock running = new ReentrantLock();

    private volatile boolean paused;

    Sweeper(
            TransactionTemplate transactions,
            Payments payments,
            Refunds refunds,
            PspCalls pspCalls,
            AttemptRisk attemptRisk,
            ReconciliationBreaks breaks,
            OrchestratorProperties properties) {
        this.transactions = transactions;
        this.payments = payments;
        this.refunds = refunds;
        this.pspCalls = pspCalls;
        this.attemptRisk = attemptRisk;
        this.breaks = breaks;
        this.properties = properties;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedDelayTask(this::sweepAll, properties.sweeper().interval());
    }

    /** Resumes stuck payments and refunds until none is left, unless the sweeper is paused. */
    void sweepAll() {
        running.lock();
        try {
            while (!paused && sweepNext()) {
                // Next one.
            }
        } catch (RuntimeException e) {
            log.error("Sweeper run failed; the next run carries on", e);
        } finally {
            running.unlock();
        }
    }

    /** Pauses the sweeper: once this returns, no run resumes anything until {@link #resume}. */
    void pause() {
        paused = true;
        running.lock();
        running.unlock();
    }

    void resume() {
        paused = false;
    }

    /** Resumes one stuck payment, or else one stuck refund, if there is one: whether there was. */
    boolean sweepNext() {
        return sweepNextPayment() || sweepNextRefund();
    }

    /**
     * Cancels every payment that has waited in <i>created</i> with no attempt open since an
     * uncounted attempt closed, for longer than {@code abandoned-after} before {@code now} on the
     * simulated clock. Safe to run again at the same time.
     */
    void cancelAbandoned(Instant now) {
        Instant cutoff = now.minus(properties.retries().abandonedAfter());
        while (Boolean.TRUE.equals(
                transactions.execute(
                        status ->
                                payments.lockNextAbandoned(cutoff)
                                        .map(
                                                paymentId -> {
                                                    log.info("Payment {} abandoned in created; canceled", paymentId);
                                                    payments.cancelAbandoned(paymentId);
                                                    return true;
                                                })
                                        .orElse(false)))) {
            // Next one.
        }
    }

    private boolean sweepNextPayment() {
        Optional<UUID> picked =
                transactions.execute(
                        status -> payments.lockNextToSweep(properties.idempotency().lockDuration()));
        if (picked.isEmpty()) {
            return false;
        }
        try {
            resume(picked.get());
        } catch (RuntimeException e) {
            // A Postgres stall, say: the payment waits for the next sweep.
            log.warn("Sweeper could not resume payment {}; it tries again later", picked.get(), e);
        }
        return true;
    }

    private void resume(UUID paymentId) {
        Payments.Payment payment = payments.payment(paymentId).orElseThrow();
        Payments.Attempt attempt = payments.attempts(paymentId).getLast();
        if (attempt.state() == State.CREATED) {
            // No risk outcome committed: ask again with the same attempt id, then commit it (T2).
            attempt = attemptRisk.decide(paymentId).attempt();
        }
        if (attempt.state().isUnknown()) {
            PspResult query = pspCalls.query(attempt);
            switch (query) {
                case PspResult.NoRecord noRecord -> attempt = backInFlight(attempt);
                case PspResult.Found found ->
                        log.info("PSP has attempt {} {}; resending its call", attempt.id(), found.state());
                default -> {
                    log.warn("Status query for attempt {} answered {}; next sweep", attempt.id(), query);
                    return;
                }
            }
        }
        Payments.Attempt sent = attempt;
        pspCalls.send(payment, sent)
                .ifPresent(
                        result ->
                                transactions.executeWithoutResult(
                                        status -> {
                                            pspCalls.apply(sent, result);
                                            stopIfFinal(sent, result);
                                        }));
    }

    private boolean sweepNextRefund() {
        Optional<UUID> picked =
                transactions.execute(
                        status -> refunds.lockNextToSweep(properties.idempotency().lockDuration()));
        if (picked.isEmpty()) {
            return false;
        }
        try {
            resumeRefund(picked.get());
        } catch (RuntimeException e) {
            log.warn("Sweeper could not resume refund {}; it tries again later", picked.get(), e);
        }
        return true;
    }

    /**
     * A refund stuck <i>requested</i> before the PSP answered is resent with the same PSP key. One
     * in <i>refund unknown</i> is queried first: no record sends it back to <i>requested</i>, a
     * record means the call ran, and either way it is resent, as for a payment.
     */
    private void resumeRefund(UUID refundId) {
        Refunds.Refund refund = refunds.refund(refundId).orElseThrow();
        if (refund.state() == RefundState.REFUND_UNKNOWN) {
            PspResult query = pspCalls.query(refund);
            switch (query) {
                case PspResult.NoRecord noRecord -> refund = refundBackToRequested(refund);
                case PspResult.Found found ->
                        log.info("PSP has refund {} {}; resending it", refund.id(), found.state());
                default -> {
                    log.warn("Status query for refund {} answered {}; next sweep", refund.id(), query);
                    return;
                }
            }
        }
        Refunds.Refund sent = refund;
        pspCalls.send(sent)
                .ifPresent(result -> transactions.executeWithoutResult(status -> pspCalls.apply(sent, result)));
    }

    /**
     * The PSP has no record of the refund: back to <i>requested</i>, unless a fact moved it on
     * meanwhile. The refund as it then stands.
     */
    private Refunds.Refund refundBackToRequested(Refunds.Refund unknown) {
        return transactions.execute(
                status -> {
                    Refunds.Refund current = refunds.lock(unknown.id()).orElseThrow();
                    if (current.state() == RefundState.REFUND_UNKNOWN) {
                        refunds.transition(current, RefundState.REQUESTED);
                        return refunds.refund(unknown.id()).orElseThrow();
                    }
                    return current;
                });
    }

    /**
     * An answer a resend with the same key would only get again: a rejection (other than too late
     * to cancel, which {@link PspCalls} applies) raises a reconciliation break, and a decline is logged.
     * A declined authorize has already moved the payment on ({@link PspCalls}: <i>retry
     * scheduled</i> or <i>failed</i>), so only a decline that left it where it was gets here. Either way the sweeper stops taking the payment up while it stays in the
     * state the call was sent from.
     */
    private void stopIfFinal(Payments.Attempt sent, PspResult result) {
        boolean rejected =
                result instanceof PspResult.Rejected r && !PspGateway.TOO_LATE_TO_CANCEL.equals(r.reason());
        if (!rejected && !(result instanceof PspResult.Declined)) {
            return;
        }
        Payments.Attempt current = payments.lockByAttempt(sent.id()).orElseThrow();
        if (current.state() != sent.state()) {
            return;
        }
        if (result instanceof PspResult.Rejected r) {
            breaks.raiseResendRejected(current, r.reason());
        } else {
            log.warn("PSP declined the resend for attempt {}; the sweeper leaves it", sent.id());
        }
        payments.stopSweeping(current.paymentId(), current.state());
    }

    /**
     * The PSP has no record of the call: the attempt goes back to the call's in-flight state,
     * unless a fact moved it on meanwhile. The attempt as it then stands.
     */
    private Payments.Attempt backInFlight(Payments.Attempt unknown) {
        return transactions.execute(
                status -> {
                    Payments.Attempt current = payments.lockByAttempt(unknown.id()).orElseThrow();
                    if (current.state() == unknown.state()) {
                        payments.transition(current, current.state().inFlightTwin().orElseThrow());
                        return payments.attempt(unknown.id()).orElseThrow();
                    }
                    return current;
                });
    }
}
