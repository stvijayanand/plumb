package plumb.orchestrator;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The refund rows (#102). A refund changes only under its payment's row lock ({@link
 * Payments#lock}), and each change is gathered with the payment's in the transaction's {@link
 * PaymentChanges}, so it is published as a {@code refund.updated} event on the payment's stream.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class Refunds {

    record Refund(
            UUID id,
            UUID paymentId,
            UUID attemptId,
            String idempotencyKey,
            long amount,
            RefundState state,
            Optional<String> pspReference,
            boolean posted) {

        /**
         * Whether it counts against what can still be refunded: unless it failed before the ledger
         * recorded it.
         */
        boolean counts() {
            return state != RefundState.FAILED || posted;
        }
    }

    private final JdbcClient jdbc;
    private final Payments payments;

    Refunds(JdbcClient jdbc, Payments payments) {
        this.jdbc = jdbc;
        this.payments = payments;
    }

    /**
     * Inserts the refund in <i>requested</i>, against the attempt that captured the payment. The
     * caller holds the payment's row lock.
     */
    Refund request(Payments.Attempt captured, String idempotencyKey, long amount) {
        UUID id = UUID.randomUUID();
        jdbc.sql(
                        """
                        INSERT INTO refund (id, payment_id, attempt_id, idempotency_key, amount, state)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """)
                .params(
                        id,
                        captured.paymentId(),
                        captured.id(),
                        idempotencyKey,
                        amount,
                        RefundState.REQUESTED.wireName())
                .update();
        payments.refundChanged(captured.paymentId(), id, null, RefundState.REQUESTED);
        return refund(id).orElseThrow();
    }

    /** Moves the refund to {@code to}. The caller holds the payment's row lock. */
    void transition(Refund refund, RefundState to) {
        jdbc.sql("UPDATE refund SET state = ?, updated_at = now() WHERE id = ?")
                .params(to.wireName(), refund.id())
                .update();
        payments.refundChanged(refund.paymentId(), refund.id(), refund.state(), to);
    }

    /** The PSP's reference for the refund, from the fact that first gave it. */
    void recordPspReference(Refund refund, String pspReference) {
        jdbc.sql("UPDATE refund SET psp_reference = coalesce(psp_reference, ?) WHERE id = ?")
                .params(pspReference, refund.id())
                .update();
    }

    /** The ledger records the refund at commit: it stays posted, whatever happens to it after. */
    void posted(Refund refund) {
        jdbc.sql("UPDATE refund SET posted = true WHERE id = ?").param(refund.id()).update();
    }

    /** Locks the refund's payment, and reads the refund, if there is one. */
    Optional<Refund> lock(UUID refundId) {
        Optional<UUID> paymentId =
                jdbc.sql("SELECT payment_id FROM refund WHERE id = ?")
                        .param(refundId)
                        .query(UUID.class)
                        .optional();
        paymentId.ifPresent(payments::lock);
        return paymentId.flatMap(id -> refund(refundId));
    }

    /**
     * Locks the refund that has waited longest on Plumb's next move, unchanged and not swept for
     * longer than {@code stuckFor} on the wall clock, whose payment no one else has locked, and
     * marks it swept now: what the sweeper takes up next. A refund waits on Plumb in
     * <i>requested</i> before the PSP has answered it, and in <i>refund unknown</i>.
     */
    Optional<UUID> lockNextToSweep(Duration stuckFor) {
        Optional<UUID> next =
                jdbc.sql(
                                """
                                SELECT r.id FROM refund r JOIN payment p ON p.id = r.payment_id
                                WHERE (r.state = 'refund_unknown'
                                       OR (r.state = 'requested' AND r.psp_reference IS NULL))
                                  AND greatest(r.updated_at, coalesce(r.swept_at, r.updated_at))
                                      < now() - make_interval(secs => ?)
                                ORDER BY r.updated_at
                                LIMIT 1
                                FOR UPDATE OF p, r SKIP LOCKED
                                """)
                        .param(stuckFor.toMillis() / 1000.0)
                        .query(UUID.class)
                        .optional();
        next.ifPresent(id -> jdbc.sql("UPDATE refund SET swept_at = now() WHERE id = ?").param(id).update());
        return next;
    }

    /** The payment's refund made with this idempotency key, which stays its key for good. */
    @Transactional(propagation = Propagation.SUPPORTS)
    Optional<UUID> refundIdByKey(UUID paymentId, String idempotencyKey) {
        return jdbc.sql("SELECT id FROM refund WHERE payment_id = ? AND idempotency_key = ?")
                .params(paymentId, idempotencyKey)
                .query(UUID.class)
                .optional();
    }

    @Transactional(propagation = Propagation.SUPPORTS)
    Optional<Refund> refund(UUID refundId) {
        return find(jdbc, refundId);
    }

    /** The payment's refunds, oldest first. */
    @Transactional(propagation = Propagation.SUPPORTS)
    List<Refund> refunds(UUID paymentId) {
        return jdbc.sql(SELECT + " WHERE payment_id = ? ORDER BY created_at, id")
                .param(paymentId)
                .query(Refunds::refund)
                .list();
    }

    /**
     * The refund, read on {@code jdbc}: for {@link Payments}, which writes the refund's events and
     * can't depend on this class, which depends on it.
     */
    static Optional<Refund> find(JdbcClient jdbc, UUID refundId) {
        return jdbc.sql(SELECT + " WHERE id = ?").param(refundId).query(Refunds::refund).optional();
    }

    /** What the payment's succeeded refunds add up to, read on {@code jdbc}: its refunded amount. */
    static long refunded(JdbcClient jdbc, UUID paymentId) {
        return jdbc.sql("SELECT coalesce(sum(amount), 0) FROM refund WHERE payment_id = ? AND state = 'succeeded'")
                .param(paymentId)
                .query(Long.class)
                .single();
    }

    private static final String SELECT =
            """
            SELECT id, payment_id, attempt_id, idempotency_key, amount, state, psp_reference, posted
            FROM refund
            """;

    private static Refund refund(ResultSet row, int n) throws SQLException {
        return new Refund(
                row.getObject("id", UUID.class),
                row.getObject("payment_id", UUID.class),
                row.getObject("attempt_id", UUID.class),
                row.getString("idempotency_key"),
                row.getLong("amount"),
                RefundState.fromWireName(row.getString("state")),
                Optional.ofNullable(row.getString("psp_reference")),
                row.getBoolean("posted"));
    }
}
