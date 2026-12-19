package plumb.orchestrator;

import java.time.OffsetDateTime;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * How a request commits around its PSP call, the same for every endpoint that makes one.
 *
 * <p>T3, after the PSP call, must not be lost to a slow database: the PSP may have moved money the
 * ledger doesn't know about yet. A Postgres stall in T3 (failure-mode row 22) is retried in the
 * request, a few times; still stalled, the request gives up with a retryable 503 that saves
 * nothing, and releases its key's lock so a replay takes over at once. The payment stays where T2
 * left it, in flight, and the replay or the {@link Sweeper} resends with the same PSP key, which the
 * PSP answers as before. T3 has no deadline of its own: it never gives up for being slow, only for
 * stalling past its retries.
 */
@Component
class RequestCommits {

    private static final Logger log = LoggerFactory.getLogger(RequestCommits.class);

    private final TransactionTemplate transactions;
    private final IdempotencyRecords idempotency;
    private final OrchestratorProperties properties;

    RequestCommits(
            TransactionTemplate transactions,
            IdempotencyRecords idempotency,
            OrchestratorProperties properties) {
        this.transactions = transactions;
        this.idempotency = idempotency;
        this.properties = properties;
    }

    /**
     * Runs T3, retrying it on a Postgres stall: what it returned, or empty if it still stalled after
     * its retries. Any other failure is thrown.
     */
    <T> Optional<T> afterPsp(TransactionCallback<T> t3) {
        OrchestratorProperties.T3 settings = properties.t3();
        for (int attempt = 1; ; attempt++) {
            try {
                return Optional.ofNullable(transactions.execute(t3));
            } catch (RuntimeException e) {
                if (!DatabaseStalls.isStall(e)) {
                    throw e;
                }
                if (attempt >= settings.attempts()) {
                    log.warn("T3 stalled {} times; left for a replay or the sweeper", attempt, e);
                    return Optional.empty();
                }
                log.warn("T3 stalled; trying again ({} of {})", attempt, settings.attempts(), e);
                try {
                    Thread.sleep(settings.backoff());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
            }
        }
    }

    /**
     * Releases a request's lock on its key, {@code lockedUntil} as its claim gave it, so a replay
     * takes over at once (failure-mode rule 2). Best effort: the lock runs out by itself.
     */
    void release(String merchantId, String key, OffsetDateTime lockedUntil) {
        try {
            transactions.executeWithoutResult(status -> idempotency.release(merchantId, key, lockedUntil));
        } catch (RuntimeException e) {
            log.warn("Could not release key {} of {}; its lock runs out by itself", key, merchantId, e);
        }
    }
}
