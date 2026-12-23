package plumb.orchestrator;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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

    /**
     * A refund waiting on a webhook-only PSP fact: <i>requested</i> once the PSP accepted it, or
     * <i>succeeded</i>. Whether it is an ACH refund, the one kind that does, is in its query_due_at.
     */
    private static final String WAITING = "((state = 'requested' AND psp_reference IS NOT NULL) OR state = 'succeeded')";

    private final JdbcClient jdbc;
    private final Payments payments;
    private final WebhookWaits waits;

    Refunds(JdbcClient jdbc, Payments payments, WebhookWaits waits) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.waits = waits;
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

    /**
     * Moves the refund to {@code to}, and sets when it is to be queried if {@code to} waits on a
     * webhook-only PSP fact ({@link WebhookWaits}). The caller holds the payment's row lock.
     */
    void transition(Refund refund, RefundState to) {
        Optional<WebhookWaits.Wait> wait = waitIn(refund, to);
        jdbc.sql("UPDATE refund SET state = ?, query_due_at = ?, query_until = ?, updated_at = now() WHERE id = ?")
                .params(to.wireName(), dueAt(wait), until(wait), refund.id())
                .update();
        payments.refundChanged(refund.paymentId(), refund.id(), refund.state(), to);
    }

    /**
     * The PSP's reference for the refund, from the fact that first gave it: the PSP has accepted
     * it, so an ACH refund in flight now waits on its success, which comes only by webhook. A fact
     * that gives it again (a duplicate, or one a status query answers) changes nothing, so a
     * recheck stays where the query put it.
     */
    void recordPspReference(Refund refund, String pspReference) {
        RefundState waitingIn = refund.state().inFlight() ? RefundState.REQUESTED : refund.state();
        Optional<WebhookWaits.Wait> wait = waitIn(refund, waitingIn);
        jdbc.sql(
                        """
                        UPDATE refund
                        SET psp_reference = ?,
                            query_due_at = ?,
                            query_until = ?
                        WHERE id = ? AND psp_reference IS NULL
                        """)
                .params(pspReference, dueAt(wait), until(wait), refund.id())
                .update();
    }

    /**
     * The PSP reported the refund succeeded at {@code succeededAt}, on the simulated clock, whether
     * by webhook or in a status query's answer: its failure wait counts from then.
     */
    void succeeded(Refund refund, Instant succeededAt) {
        jdbc.sql("UPDATE refund SET succeeded_at = ? WHERE id = ?")
                .params(succeededAt.atOffset(ZoneOffset.UTC), refund.id())
                .update();
    }

    private Optional<WebhookWaits.Wait> waitIn(Refund refund, RefundState state) {
        Method method = payments.payment(refund.paymentId()).orElseThrow().method();
        Optional<Instant> succeededAt =
                jdbc.sql("SELECT succeeded_at FROM refund WHERE id = ?")
                        .param(refund.id())
                        .query((row, n) -> Optional.ofNullable(row.getObject(1, OffsetDateTime.class)))
                        .single()
                        .map(OffsetDateTime::toInstant);
        return waits.refundWaiting(state, method, succeededAt);
    }

    private static OffsetDateTime dueAt(Optional<WebhookWaits.Wait> wait) {
        return wait.map(w -> w.dueAt().atOffset(ZoneOffset.UTC)).orElse(null);
    }

    private static OffsetDateTime until(Optional<WebhookWaits.Wait> wait) {
        return wait.flatMap(WebhookWaits.Wait::until).map(at -> at.atOffset(ZoneOffset.UTC)).orElse(null);
    }

    /**
     * The refunds that have waited on a webhook-only PSP fact
     * until {@code now} or longer, on the simulated clock: <i>requested</i> with the PSP's
     * reference, or <i>succeeded</i>. Earliest first.
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    List<UUID> queriesDue(Instant now) {
        return jdbc.sql(
                        """
                        SELECT id FROM refund
                        WHERE %s
                          AND query_due_at <= ?
                        ORDER BY query_due_at
                        """
                                .formatted(WAITING))
                .param(now.atOffset(ZoneOffset.UTC))
                .query(UUID.class)
                .list();
    }

    /** The earliest query due after {@code after} and before {@code before}, on the simulated clock. */
    @Transactional(propagation = Propagation.SUPPORTS)
    Optional<Instant> nextQueryDue(Instant after, Instant before) {
        return jdbc.sql(
                        """
                        SELECT min(query_due_at) FROM refund
                        WHERE %s
                          AND query_due_at > ? AND query_due_at < ?
                        """
                                .formatted(WAITING))
                .params(after.atOffset(ZoneOffset.UTC), before.atOffset(ZoneOffset.UTC))
                .query((row, n) -> Optional.ofNullable(row.getObject(1, OffsetDateTime.class)))
                .single()
                .map(OffsetDateTime::toInstant);
    }

    /**
     * The query at {@code now} found the refund still waiting: it is queried again at {@code at},
     * or never if that is past its rechecks' end; unless it is no longer due at {@code now}, having
     * entered its state anew since it was found due. The caller holds the payment's row lock.
     */
    void queryAgain(Refund refund, Instant now, Instant at) {
        jdbc.sql(
                        """
                        UPDATE refund
                        SET query_due_at = CASE WHEN query_until < :at THEN NULL ELSE :at END
                        WHERE id = :id AND query_due_at <= :now
                        """)
                .param("at", at.atOffset(ZoneOffset.UTC))
                .param("id", refund.id())
                .param("now", now.atOffset(ZoneOffset.UTC))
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
