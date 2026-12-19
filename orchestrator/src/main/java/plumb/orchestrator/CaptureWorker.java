package plumb.orchestrator;

import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The capture worker (design doc section 3): captures every <i>authorized</i> card payment in full,
 * once. It picks a payment with {@code SKIP LOCKED}, so two workers never take the same one, and
 * commits it to <i>capturing</i> before the PSP call, keyed {@code <attempt id>:capture}, so it is
 * never picked again; the PSP's answer is applied through {@link PspCalls}. A capture with no answer
 * that says what happened leaves the payment <i>capture unknown</i>; that, or a payment left in
 * <i>capturing</i> by a crash, is the {@link Sweeper}'s to resolve.
 *
 * <p>The worker can be paused, as if it were down (failure-mode row 24): authorized payments then
 * wait for it, and it picks them up when it resumes. Game days and tests use it.
 */
@Component
class CaptureWorker implements SchedulingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(CaptureWorker.class);

    private final TransactionTemplate transactions;
    private final Payments payments;
    private final PspCalls pspCalls;
    private final OrchestratorProperties properties;

    /** Held for each run, so {@link #pause} can wait for a run in progress to finish. */
    private final ReentrantLock running = new ReentrantLock();

    private volatile boolean paused;

    CaptureWorker(
            TransactionTemplate transactions,
            Payments payments,
            PspCalls pspCalls,
            OrchestratorProperties properties) {
        this.transactions = transactions;
        this.payments = payments;
        this.pspCalls = pspCalls;
        this.properties = properties;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedDelayTask(this::captureAll, properties.captureWorker().interval());
    }

    /** Captures authorized payments until there are none left, unless the worker is paused. */
    void captureAll() {
        running.lock();
        try {
            while (!paused && captureNext()) {
                // Next one.
            }
        } catch (RuntimeException e) {
            log.error("Capture worker run failed; the next run carries on", e);
        } finally {
            running.unlock();
        }
    }

    /**
     * Pauses the worker: once this returns, no run captures anything until {@link #resume}. A run
     * in progress finishes the capture it is on first.
     */
    void pause() {
        paused = true;
        running.lock();
        running.unlock();
    }

    /** Resumes the worker: its next run captures what is waiting. */
    void resume() {
        paused = false;
    }

    /** Captures one authorized payment, if there is one: whether there was. */
    boolean captureNext() {
        Optional<Payments.Attempt> picked =
                transactions.execute(
                        status ->
                                payments.lockNextToCapture()
                                        .map(
                                                attempt -> {
                                                    payments.transition(attempt, State.CAPTURING);
                                                    return attempt;
                                                }));
        if (picked.isEmpty()) {
            return false;
        }
        Payments.Attempt capturing = payments.attempt(picked.get().id()).orElseThrow();
        Payments.Payment payment = payments.payment(capturing.paymentId()).orElseThrow();
        pspCalls.send(payment, capturing)
                .ifPresent(result -> transactions.executeWithoutResult(status -> pspCalls.apply(capturing, result)));
        return true;
    }
}
