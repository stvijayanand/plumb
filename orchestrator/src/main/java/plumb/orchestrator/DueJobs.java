package plumb.orchestrator;

import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import plumb.ledger.Ledger;

/**
 * The orchestrator's jobs on the simulated clock (ADR 0015), which {@link ClockAdvances} runs at
 * the end of each step, once that step's PSP facts are in: the ledger's expiry job, which closes
 * every pending entry whose grace period has passed; scheduled retries falling due ({@link DueRetries}),
 * which open the next attempt of every payment whose retry is due; and the sweeper's cancel of payments
 * abandoned in <i>created</i> ({@link Sweeper#cancelAbandoned}). Each job is safe to run again at
 * the same time.
 */
@Component
class DueJobs {

    private final TransactionTemplate transactions;
    private final Ledger ledger;
    private final DueRetries retries;
    private final Sweeper sweeper;
    private final Payments payments;
    private final OrchestratorProperties properties;

    DueJobs(
            TransactionTemplate transactions,
            Ledger ledger,
            DueRetries retries,
            Sweeper sweeper,
            Payments payments,
            OrchestratorProperties properties) {
        this.transactions = transactions;
        this.ledger = ledger;
        this.retries = retries;
        this.sweeper = sweeper;
        this.payments = payments;
        this.properties = properties;
    }

    /**
     * The earliest time after {@code after} and before {@code before} at which a payment job has
     * work (a retry falls due, a payment abandoned in <i>created</i> is to be canceled), so an
     * advance stops there and the job runs on time.
     */
    Optional<Instant> nextDue(Instant after, Instant before) {
        return payments.nextDue(after, before, properties.retries().abandonedAfter());
    }

    /** Runs every job due at {@code now}. */
    void runAt(Instant now) {
        transactions.executeWithoutResult(status -> ledger.expirePendingEntries(now));
        retries.runAt(now);
        sweeper.cancelAbandoned(now);
    }
}
