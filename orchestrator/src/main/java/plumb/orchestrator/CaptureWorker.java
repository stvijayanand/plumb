package plumb.orchestrator;

import java.util.Optional;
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
 * never picked again; the PSP's answer goes through the apply-PSP-fact function. A payment left in
 * <i>capturing</i> (a crash, an answer other than captured) is the sweeper's, which comes later.
 */
@Component
class CaptureWorker implements SchedulingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(CaptureWorker.class);

    private final TransactionTemplate transactions;
    private final Payments payments;
    private final PspFacts facts;
    private final PspGateway psps;
    private final OrchestratorProperties properties;

    CaptureWorker(
            TransactionTemplate transactions,
            Payments payments,
            PspFacts facts,
            PspGateway psps,
            OrchestratorProperties properties) {
        this.transactions = transactions;
        this.payments = payments;
        this.facts = facts;
        this.psps = psps;
        this.properties = properties;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedDelayTask(this::captureAll, properties.captureWorker().interval());
    }

    /** Captures authorized payments until there are none left. */
    void captureAll() {
        try {
            while (captureNext()) {
                // Next one.
            }
        } catch (RuntimeException e) {
            log.error("Capture worker run failed; the next run carries on", e);
        }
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
        Payments.Attempt attempt = picked.get();
        PspResult result =
                psps.capture(
                        attempt.psp(),
                        attempt.id().toString(),
                        attempt.authorizedAmount());
        if (result instanceof PspResult.Completed completed) {
            transactions.executeWithoutResult(status -> facts.apply(completed.fact()));
        } else {
            log.warn("Capture of attempt {} answered {}; left capturing", attempt.id(), result);
        }
        return true;
    }
}
