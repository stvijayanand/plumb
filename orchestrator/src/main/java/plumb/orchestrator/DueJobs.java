package plumb.orchestrator;

import java.time.Instant;
import java.util.Optional;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import plumb.ledger.Ledger;

/**
 * The orchestrator's jobs on the simulated clock (ADR 0015), which {@link ClockAdvances} runs at
 * the end of each step, once that step's PSP facts are in: the ledger's expiry job, which closes
 * every pending entry whose grace period has passed; scheduled retries falling due ({@link DueRetries}),
 * which open the next attempt of every payment whose retry is due; the sweeper's cancel of payments
 * abandoned in <i>created</i> ({@link Sweeper#cancelAbandoned}); and, first, the sweeper's query of
 * payments and refunds that have waited too long on a webhook-only PSP fact ({@link
 * Sweeper#queryOverdue}), so the facts it recovers are in before the other jobs run. Each job is
 * safe to run again at the same time.
 */
@Component
class DueJobs {

    private final TransactionTemplate transactions;
    private final Ledger ledger;
    private final DueRetries retries;
    private final Sweeper sweeper;
    private final Payments payments;
    private final Refunds refunds;
    private final OrchestratorProperties properties;

    DueJobs(
            TransactionTemplate transactions,
            Ledger ledger,
            DueRetries retries,
            Sweeper sweeper,
            Payments payments,
            Refunds refunds,
            OrchestratorProperties properties) {
        this.transactions = transactions;
        this.ledger = ledger;
        this.retries = retries;
        this.sweeper = sweeper;
        this.payments = payments;
        this.refunds = refunds;
        this.properties = properties;
    }

    /**
     * The earliest time after {@code after} and before {@code before} at which a payment job has
     * work (a retry falls due, a payment abandoned in <i>created</i> is to be canceled, a payment or
     * refund waiting on a webhook-only fact is to be queried), so an advance stops there and the
     * job runs on time.
     */
    Optional<Instant> nextDue(Instant after, Instant before) {
        return Stream.of(
                        payments.nextDue(after, before, properties.retries().abandonedAfter()),
                        refunds.nextQueryDue(after, before))
                .flatMap(Optional::stream)
                .min(Instant::compareTo);
    }

    /** Runs every job due at {@code now}. */
    void runAt(Instant now) {
        sweeper.queryOverdue(now);
        transactions.executeWithoutResult(status -> ledger.expirePendingEntries(now));
        retries.runAt(now);
        sweeper.cancelAbandoned(now);
    }
}
