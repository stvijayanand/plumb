package plumb.orchestrator;

import java.time.Instant;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import plumb.ledger.Ledger;

/**
 * The orchestrator's jobs on the simulated clock (ADR 0015), which {@link ClockAdvances} runs at
 * the end of each step, once that step's PSP facts are in: so far the ledger's expiry job, which
 * closes every pending entry whose grace period has passed. Each job is safe to run again at the
 * same time.
 */
@Component
class DueJobs {

    private final TransactionTemplate transactions;
    private final Ledger ledger;

    DueJobs(TransactionTemplate transactions, Ledger ledger) {
        this.transactions = transactions;
        this.ledger = ledger;
    }

    /** Runs every job due at {@code now}. */
    void runAt(Instant now) {
        transactions.executeWithoutResult(status -> ledger.expirePendingEntries(now));
    }
}
