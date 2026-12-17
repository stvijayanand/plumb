package plumb.orchestrator;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * API idempotency records (ADR 0007), unique per merchant, written in the payment's transactions.
 * The first request claims its key with a lock, 30 s by default; a duplicate while the lock is live is told
 * the request is in progress; a replay after the lock ran out, or was released, takes the key
 * over; a replay of a completed request gets the saved response. Records are purged 7 days after
 * they were made. Times here are wall-clock time (ADR 0015).
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class IdempotencyRecords {

    /** How long a record is kept. */
    static final Duration RETENTION = Duration.ofDays(7);

    /** What claiming a key found. */
    sealed interface Claim {

        /** The key is this request's, new: go on. Its lock runs until {@code lockedUntil}. */
        record Claimed(OffsetDateTime lockedUntil) implements Claim {}

        /**
         * The key's request stopped without a response, and this request took the key over:
         * resume the resource it was working on. Its lock runs until {@code lockedUntil}.
         */
        record TakenOver(String resourceId, OffsetDateTime lockedUntil) implements Claim {}

        /** The key's request completed: its saved response. */
        record Completed(int code, String body) implements Claim {}

        /** The key's request is still running. */
        record InProgress() implements Claim {}

        /** The key was used for a different request. */
        record Reused() implements Claim {}
    }

    private final JdbcClient jdbc;

    /** How long a claim holds its key before a replay may take it over, in seconds. */
    private final double lockSeconds;

    IdempotencyRecords(JdbcClient jdbc, OrchestratorProperties properties) {
        this.jdbc = jdbc;
        this.lockSeconds = properties.idempotency().lockDuration().toMillis() / 1000.0;
    }

    /**
     * Claims the merchant's key for this request, or says why not. A concurrent claim of the same
     * key waits for this one's transaction, then finds it.
     */
    Claim claim(String merchantId, String key, String endpoint, byte[] requestHash) {
        Optional<OffsetDateTime> inserted =
                jdbc.sql(
                                """
                                INSERT INTO idempotency_record (merchant_id, key, endpoint, request_hash,
                                                                status, locked_until)
                                VALUES (?, ?, ?, ?, 'in_progress', now() + make_interval(secs => ?))
                                ON CONFLICT (merchant_id, key) DO NOTHING
                                RETURNING locked_until
                                """)
                        .params(merchantId, key, endpoint, requestHash, lockSeconds)
                        .query((row, n) -> row.getObject("locked_until", OffsetDateTime.class))
                        .optional();
        if (inserted.isPresent()) {
            return new Claim.Claimed(inserted.get());
        }
        Claim found =
                jdbc.sql(
                                """
                                SELECT endpoint, request_hash, status, response_code, response_body
                                FROM idempotency_record WHERE merchant_id = ? AND key = ?
                                """)
                        .params(merchantId, key)
                        .query(
                                (row, n) -> {
                                    if (!row.getString("endpoint").equals(endpoint)
                                            || !Arrays.equals(row.getBytes("request_hash"), requestHash)) {
                                        return (Claim) new Claim.Reused();
                                    }
                                    if (row.getString("status").equals("completed")) {
                                        return new Claim.Completed(
                                                row.getInt("response_code"), row.getString("response_body"));
                                    }
                                    return new Claim.InProgress();
                                })
                        .single();
        if (!(found instanceof Claim.InProgress)) {
            return found;
        }
        // Take the key over if its lock has run out. Of two replays racing for it, the row lock
        // lets one through; the other finds the new lock and is told the request is in progress.
        return jdbc.sql(
                        """
                        UPDATE idempotency_record SET locked_until = now() + make_interval(secs => ?)
                        WHERE merchant_id = ? AND key = ? AND status = 'in_progress'
                          AND locked_until <= now()
                        RETURNING resource_id, locked_until
                        """)
                .params(lockSeconds, merchantId, key)
                .query(
                        (row, n) ->
                                (Claim)
                                        new Claim.TakenOver(
                                                row.getString("resource_id"),
                                                row.getObject("locked_until", OffsetDateTime.class)))
                .optional()
                .orElseGet(Claim.InProgress::new);
    }

    /** Names the resource the key's request created. */
    void resource(String merchantId, String key, String resourceId) {
        jdbc.sql("UPDATE idempotency_record SET resource_id = ? WHERE merchant_id = ? AND key = ?")
                .params(resourceId, merchantId, key)
                .update();
    }

    /**
     * Releases the lock a request holds on its key, {@code lockedUntil} as its claim gave it, when
     * it failed without a response to save, so a replay can take the key over at once. A lock
     * another request has since taken over isn't this request's, and stays.
     */
    void release(String merchantId, String key, OffsetDateTime lockedUntil) {
        jdbc.sql(
                        """
                        UPDATE idempotency_record SET locked_until = now()
                        WHERE merchant_id = ? AND key = ? AND status = 'in_progress'
                          AND locked_until = ?
                        """)
                .params(merchantId, key, lockedUntil)
                .update();
    }

    /**
     * Saves the key's response and releases its lock, unless another request that took the key
     * over saved first: the response every replay gets from now on, whichever it is.
     */
    Claim.Completed complete(String merchantId, String key, int code, String body) {
        jdbc.sql(
                        """
                        UPDATE idempotency_record
                        SET status = 'completed', response_code = ?, response_body = ?,
                            locked_until = now()
                        WHERE merchant_id = ? AND key = ? AND status = 'in_progress'
                        """)
                .params(code, body, merchantId, key)
                .update();
        return jdbc.sql(
                        """
                        SELECT response_code, response_body FROM idempotency_record
                        WHERE merchant_id = ? AND key = ?
                        """)
                .params(merchantId, key)
                .query(
                        (row, n) ->
                                new Claim.Completed(
                                        row.getInt("response_code"), row.getString("response_body")))
                .single();
    }

    /** Deletes every record made more than {@link #RETENTION} before {@code now}: how many. */
    int purge(Instant now) {
        return jdbc.sql("DELETE FROM idempotency_record WHERE created_at < ?")
                .param(Timestamp.from(now.minus(RETENTION)))
                .update();
    }
}
