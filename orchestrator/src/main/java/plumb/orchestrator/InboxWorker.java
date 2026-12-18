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
 * The inbox worker (design doc section 3): applies each PSP fact the {@link Inbox} holds through
 * the apply-PSP-fact function, oldest first, and records the outcome in the same transaction as the
 * fact's effect, so a fact is applied once even if the worker dies halfway. It picks a fact with
 * {@code SKIP LOCKED}, then waits for the payment's row lock like any other writer, so a fact that
 * arrives while a request's T3 holds the payment is applied after it, or T3 finds it applied.
 *
 * <p>A fact that fails to apply (a lock timeout, say) rolls back and is tried again on the next
 * run; until then the facts after it wait, so facts are never applied out of the order they came.
 */
@Component
class InboxWorker implements SchedulingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(InboxWorker.class);

    private final TransactionTemplate transactions;
    private final Inbox inbox;
    private final PspFacts facts;
    private final OrchestratorProperties properties;

    /** Held for each run, so runs never overlap. */
    private final ReentrantLock running = new ReentrantLock();

    InboxWorker(
            TransactionTemplate transactions,
            Inbox inbox,
            PspFacts facts,
            OrchestratorProperties properties) {
        this.transactions = transactions;
        this.inbox = inbox;
        this.facts = facts;
        this.properties = properties;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedDelayTask(this::applyAll, properties.inboxWorker().interval());
    }

    /** Applies stored facts until none is left. */
    void applyAll() {
        running.lock();
        try {
            while (applyNext()) {
                // Next one.
            }
        } catch (RuntimeException e) {
            log.error("Inbox worker run failed; the next run tries again", e);
        } finally {
            running.unlock();
        }
    }

    /** Applies one stored fact, if there is one: whether there was. */
    boolean applyNext() {
        Optional<Inbox.Stored> applied =
                transactions.execute(
                        status ->
                                inbox.lockNext()
                                        .map(
                                                stored -> {
                                                    inbox.processed(stored.id(), facts.apply(stored.fact()));
                                                    return stored;
                                                }));
        return applied.isPresent();
    }
}
