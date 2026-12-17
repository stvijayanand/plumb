package plumb.orchestrator;

import java.util.Arrays;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * API idempotency records (ADR 0007), unique per merchant, written in the payment's transactions.
 * The first request claims its key with a 30 s lock; a replay of a completed request gets the
 * saved response. Taking over an expired lock, the 7-day purge and the expired-key answer come with
 * the ticket for ADR 0007's full behaviour.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class IdempotencyRecords {

    /** What claiming a key found. */
    sealed interface Claim {

        /** The key is this request's: go on. */
        record Claimed() implements Claim {}

        /** The key's request completed: its saved response. */
        record Completed(int code, String body) implements Claim {}

        /** The key's request is still running. */
        record InProgress() implements Claim {}

        /** The key was used for a different request. */
        record Reused() implements Claim {}
    }

    private final JdbcClient jdbc;

    IdempotencyRecords(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Claims the merchant's key for this request, or says why not. A concurrent claim of the same
     * key waits for this one's transaction, then finds it.
     */
    Claim claim(String merchantId, String key, String endpoint, byte[] requestHash) {
        int inserted =
                jdbc.sql(
                                """
                                INSERT INTO idempotency_record (merchant_id, key, endpoint, request_hash,
                                                                status, locked_until)
                                VALUES (?, ?, ?, ?, 'in_progress', now() + interval '30 seconds')
                                ON CONFLICT (merchant_id, key) DO NOTHING
                                """)
                        .params(merchantId, key, endpoint, requestHash)
                        .update();
        if (inserted == 1) {
            return new Claim.Claimed();
        }
        return jdbc.sql(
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
    }

    /** Names the resource the key's request created. */
    void resource(String merchantId, String key, String resourceId) {
        jdbc.sql("UPDATE idempotency_record SET resource_id = ? WHERE merchant_id = ? AND key = ?")
                .params(resourceId, merchantId, key)
                .update();
    }

    /** Saves the key's response, which every replay gets from now on, and releases its lock. */
    void complete(String merchantId, String key, int code, String body) {
        jdbc.sql(
                        """
                        UPDATE idempotency_record
                        SET status = 'completed', response_code = ?, response_body = ?,
                            locked_until = now()
                        WHERE merchant_id = ? AND key = ? AND status = 'in_progress'
                        """)
                .params(code, body, merchantId, key)
                .update();
    }
}
