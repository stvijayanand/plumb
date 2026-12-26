package plumb.orchestrator;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import plumb.outbox.NewEvent;
import plumb.outbox.Outbox;

/**
 * The payment and attempt rows, and their {@code payments} events. Every state change goes through
 * here and is gathered in the transaction's {@link PaymentChanges}. When the transaction is about
 * to commit, its last writes happen in this order: each changed payment's version is raised, the
 * ledger records what the changes imply (writing its own {@code ledger.entries} events), and the
 * {@code payments} events are appended to the outbox, last (ADR 0009). A change to a payment is
 * made under its row lock ({@link #lock}).
 *
 * <p>Each event is a fat snapshot of the payment, or of one attempt or refund, as it stands at commit, with
 * the transition that led there. Its {@code aggregate_version} is the payment's version, which is
 * raised once per event, and its id is derived from the payment and that version, so a retried
 * transaction produces the same id.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class Payments {

    record Payment(
            UUID id,
            String merchantId,
            String idempotencyKey,
            Method method,
            long amount,
            String pspToken,
            String invoiceReference,
            PayerContext.Payer payer,
            PayerContext.PaymentMethod paymentMethod,
            State state,
            long version) {}

    /**
     * The risk outcome committed for an attempt (T2), which never changes after: the risk
     * decision, which names its rule set, or the fallback, which names its fallback policy and why
     * it was used.
     *
     * @param value approve, decline, review or step up
     * @param reason why the fallback was used ({@code RISK_TIMEOUT}, {@code RISK_ERROR}, {@code
     *     RISK_CIRCUIT_OPEN}); null for a risk decision
     * @param reasonCodes the risk service's reason codes; empty for a fallback
     */
    record RiskOutcome(
            RiskDecision value,
            boolean fallback,
            String ruleSet,
            String fallbackPolicy,
            String reason,
            List<String> reasonCodes) {

        static RiskOutcome decided(RiskClient.RiskReply reply) {
            return new RiskOutcome(reply.decision(), false, reply.ruleSet(), null, null, reply.reasonCodes());
        }

        static RiskOutcome fallback(RiskDecision value, String fallbackPolicy, String reason) {
            return new RiskOutcome(value, true, null, fallbackPolicy, reason, List.of());
        }

        /** A fallback that declined: the attempt ends {@code RISK_UNAVAILABLE} and doesn't count. */
        boolean riskUnavailable() {
            return fallback && value == RiskDecision.DECLINE;
        }
    }

    /** Why an attempt closed without counting toward the cap: the fallback declined it. */
    static final String RISK_UNAVAILABLE = "RISK_UNAVAILABLE";

    /**
     * Why an attempt closed without counting toward the cap: every PSP for its method had its
     * circuit open, so it made no PSP call (#138).
     */
    static final String PSP_UNAVAILABLE = "PSP_UNAVAILABLE";

    /** An attempt. Its {@code psp} is null until T2 routes it, and stays null if it ends at risk. */
    record Attempt(
            UUID id,
            UUID paymentId,
            int number,
            String psp,
            State state,
            Optional<RiskOutcome> riskOutcome,
            Optional<String> pspReference,
            long authorizedAmount,
            long capturedAmount,
            Optional<String> uncountedReason) {

        /** Whether it counts toward the payment's cap of 3 attempts. */
        boolean counted() {
            return uncountedReason.isEmpty();
        }

        /** Whether its risk outcome is review: it waits for an analyst's decision. */
        boolean goesToReview() {
            return riskOutcome.map(o -> o.value() == RiskDecision.REVIEW).orElse(false);
        }

        /** Whether its risk outcome is step up: the PSP is to authenticate the payer. */
        boolean stepsUp() {
            return riskOutcome.map(o -> o.value() == RiskDecision.STEP_UP).orElse(false);
        }
    }

    static final String TOPIC = "payments";
    static final String AGGREGATE_TYPE = "payment";

    /**
     * The major schema version of each event type's payload. {@code attempt.updated} and {@code
     * payment.updated} are at 2: an attempt's PSP may be null (#136); {@code attempt.updated} is at 3,
     * which adds the risk decision's reason codes (#148), and {@code payment.updated} at 3, which
     * adds the payer and payment method (#151).
     */
    private static int schemaVersion(String type) {
        return switch (type) {
            case "attempt.updated" -> 3;
            case "payment.updated" -> 3;
            default -> 1;
        };
    }

    private final JdbcClient jdbc;
    private final Outbox outbox;
    private final WebhookWaits waits;
    private final Object changesKey = new Object();

    Payments(JdbcClient jdbc, Outbox outbox, WebhookWaits waits) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.waits = waits;
    }

    /**
     * Records with the ledger at the end of the transaction, after every payment change and before
     * the {@code payments} events. The recording throws to roll the transaction back.
     */
    void recordAtCommit(Runnable ledgerRecording) {
        changes().ledgerRecordings.add(ledgerRecording);
    }

    /**
     * Gathers a refund's state change, {@code from} null for a refund just requested, to be
     * published as a {@code refund.updated} event with the payment's other events at commit.
     */
    void refundChanged(UUID paymentId, UUID refundId, RefundState from, RefundState to) {
        changes().refund(paymentId, refundId, from, to);
    }

    /**
     * Publishes a reconciliation break raised against the payment as a {@code break.raised} event,
     * with the payment's other events at commit. The payment itself doesn't change.
     */
    void breakRaised(UUID paymentId, PaymentChanges.RaisedBreak raised) {
        changes().raisedBreak(paymentId, raised);
    }

    /** The transaction's changes, registered to be written when it commits. */
    private PaymentChanges changes() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("payment changes need a transaction");
        }
        PaymentChanges changes = (PaymentChanges) TransactionSynchronizationManager.getResource(changesKey);
        if (changes == null) {
            PaymentChanges created = new PaymentChanges();
            TransactionSynchronizationManager.bindResource(changesKey, created);
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void beforeCommit(boolean readOnly) {
                            write(created);
                        }

                        @Override
                        public void afterCompletion(int status) {
                            TransactionSynchronizationManager.unbindResource(changesKey);
                        }
                    });
            changes = created;
        }
        return changes;
    }

    private void write(PaymentChanges changes) {
        List<NewEvent> events = new ArrayList<>();
        changes.payments.forEach(
                (paymentId, changed) -> {
                    int count =
                            changed.attempts.size()
                                    + (changed.payment == null ? 0 : 1)
                                    + changed.refunds.size()
                                    + changed.breaks.size();
                    long version = raiseVersion(paymentId, count) - count;
                    Payment payment = payment(paymentId).orElseThrow();
                    List<Attempt> attempts = attempts(paymentId);
                    long refunded = Refunds.refunded(jdbc, paymentId);
                    for (Map.Entry<UUID, PaymentChanges.Transition> attempt : changed.attempts.entrySet()) {
                        version++;
                        Attempt current =
                                attempts.stream()
                                        .filter(a -> a.id().equals(attempt.getKey()))
                                        .findFirst()
                                        .orElseThrow();
                        events.add(
                                event(
                                        paymentId,
                                        version,
                                        "attempt.updated",
                                        PaymentSnapshots.attempt(payment, current, attempt.getValue(), version)));
                    }
                    if (changed.payment != null) {
                        version++;
                        events.add(
                                event(
                                        paymentId,
                                        version,
                                        "payment.updated",
                                        PaymentSnapshots.payment(
                                                payment, attempts, refunded, changed.payment, version)));
                    }
                    for (Map.Entry<UUID, PaymentChanges.RefundTransition> refund : changed.refunds.entrySet()) {
                        version++;
                        Refunds.Refund current = Refunds.find(jdbc, refund.getKey()).orElseThrow();
                        String psp =
                                attempts.stream()
                                        .filter(a -> a.id().equals(current.attemptId()))
                                        .findFirst()
                                        .orElseThrow()
                                        .psp();
                        events.add(
                                event(
                                        paymentId,
                                        version,
                                        "refund.updated",
                                        PaymentSnapshots.refund(payment, current, psp, refund.getValue(), version)));
                    }
                    for (PaymentChanges.RaisedBreak raised : changed.breaks) {
                        version++;
                        events.add(
                                event(
                                        paymentId,
                                        version,
                                        "break.raised",
                                        PaymentSnapshots.breakRaised(payment, raised, version)));
                    }
                });
        changes.ledgerRecordings.forEach(Runnable::run);
        if (!events.isEmpty()) {
            outbox.append(events);
        }
    }

    private static NewEvent event(UUID paymentId, long version, String type, Object payload) {
        UUID eventId =
                UUID.nameUUIDFromBytes(
                        ("payments:" + paymentId + ":" + version).getBytes(StandardCharsets.UTF_8));
        return new NewEvent(
                eventId, TOPIC, type, schemaVersion(type), AGGREGATE_TYPE, paymentId.toString(), payload);
    }

    /** Inserts the payment in <i>created</i>, with its first attempt, which has no PSP until T2 routes it. */
    Attempt create(
            UUID paymentId,
            String merchantId,
            String idempotencyKey,
            Method method,
            long amount,
            String pspToken,
            String invoiceReference,
            PayerContext.Payer payer,
            PayerContext.PaymentMethod paymentMethod) {
        jdbc.sql(
                        """
                        INSERT INTO payment (id, merchant_id, idempotency_key, method, amount,
                                             psp_token, invoice_reference, payer, payment_method, state)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?)
                        """)
                .params(
                        paymentId,
                        merchantId,
                        idempotencyKey,
                        method.wireName(),
                        amount,
                        pspToken,
                        invoiceReference,
                        PayerContext.json(payer),
                        PayerContext.json(paymentMethod),
                        State.CREATED.wireName())
                .update();
        UUID attemptId = UUID.randomUUID();
        jdbc.sql(
                        """
                        INSERT INTO attempt (id, payment_id, number, state)
                        VALUES (?, ?, 1, ?)
                        """)
                .params(attemptId, paymentId, State.CREATED.wireName())
                .update();
        changes().payment(paymentId, null, State.CREATED);
        changes().attempt(paymentId, attemptId, null, State.CREATED);
        return attempt(attemptId).orElseThrow();
    }

    /**
     * Opens the payment's next attempt, in <i>created</i> with no PSP until T2 routes it, after an
     * attempt that closed uncounted: the payment itself stays in <i>created</i>.
     */
    Attempt openAttempt(UUID paymentId) {
        int number = currentAttempt(paymentId).number() + 1;
        UUID attemptId = UUID.randomUUID();
        jdbc.sql(
                        """
                        INSERT INTO attempt (id, payment_id, number, state)
                        VALUES (?, ?, ?, ?)
                        """)
                .params(attemptId, paymentId, number, State.CREATED.wireName())
                .update();
        changes().attempt(paymentId, attemptId, null, State.CREATED);
        return attempt(attemptId).orElseThrow();
    }

    /**
     * Closes the attempt <i>declined</i> without counting it toward the cap, for {@code reason}
     * ({@code RISK_UNAVAILABLE} or {@code PSP_UNAVAILABLE}), at {@code at} on the simulated clock: the payment stays in
     * <i>created</i>, where the next attempt opens.
     */
    void closeUncounted(Attempt attempt, String reason, Instant at) {
        jdbc.sql("UPDATE attempt SET state = ?, uncounted_reason = ?, uncounted_at = ? WHERE id = ?")
                .params(State.DECLINED.wireName(), reason, at.atOffset(ZoneOffset.UTC), attempt.id())
                .update();
        changes().attempt(attempt.paymentId(), attempt.id(), attempt.state(), State.DECLINED);
    }

    /**
     * The attempt <i>failed</i>, and its payment waits <i>retry scheduled</i> until {@code retryAt}
     * on the simulated clock, when its next attempt opens.
     */
    void scheduleRetry(Attempt attempt, Instant retryAt) {
        jdbc.sql("UPDATE attempt SET state = ? WHERE id = ?")
                .params(State.FAILED.wireName(), attempt.id())
                .update();
        jdbc.sql("UPDATE payment SET state = ?, retry_at = ? WHERE id = ?")
                .params(State.RETRY_SCHEDULED.wireName(), retryAt.atOffset(ZoneOffset.UTC), attempt.paymentId())
                .update();
        changes().attempt(attempt.paymentId(), attempt.id(), attempt.state(), State.FAILED);
        changes().payment(attempt.paymentId(), attempt.state(), State.RETRY_SCHEDULED);
    }

    /**
     * The scheduled retry falls due: the payment goes back to <i>created</i> and opens its next
     * attempt, with no PSP until T2 routes it. The caller holds the payment's row lock.
     */
    Attempt openScheduledAttempt(UUID paymentId) {
        jdbc.sql("UPDATE payment SET state = ?, retry_at = NULL WHERE id = ?")
                .params(State.CREATED.wireName(), paymentId)
                .update();
        changes().payment(paymentId, State.RETRY_SCHEDULED, State.CREATED);
        return openAttempt(paymentId);
    }

    /**
     * The attempt a scheduled retry opened closed uncounted: the payment goes from <i>created</i>
     * back to <i>retry scheduled</i>, until {@code retryAt} on the simulated clock. The caller
     * holds the payment's row lock.
     */
    void rescheduleRetry(UUID paymentId, Instant retryAt) {
        jdbc.sql("UPDATE payment SET state = ?, retry_at = ? WHERE id = ?")
                .params(State.RETRY_SCHEDULED.wireName(), retryAt.atOffset(ZoneOffset.UTC), paymentId)
                .update();
        changes().payment(paymentId, State.CREATED, State.RETRY_SCHEDULED);
    }

    /** How many of the payment's attempts count toward its cap: never the attempt number. */
    @Transactional(propagation = Propagation.SUPPORTS)
    long countedAttempts(UUID paymentId) {
        return attempts(paymentId).stream().filter(Attempt::counted).count();
    }

    /**
     * The earliest time after {@code after} and before {@code before}, on the simulated clock, at
     * which a due job has work: a scheduled retry falls due, a payment left in <i>created</i>
     * after an uncounted attempt has waited {@code abandonedAfter}, or a payment that waits on a
     * webhook-only PSP fact is to be queried. A clock advance stops there.
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    Optional<Instant> nextDue(Instant after, Instant before, Duration abandonedAfter) {
        return jdbc.sql(
                        """
                        SELECT min(due) FROM (
                            SELECT retry_at AS due FROM payment WHERE state = 'retry_scheduled'
                            UNION ALL
                            SELECT max(a.uncounted_at) + make_interval(secs => ?) AS due
                            FROM payment p JOIN attempt a ON a.payment_id = p.id
                            WHERE p.state = 'created'
                            GROUP BY p.id
                            HAVING bool_and(a.state <> 'created')
                            UNION ALL
                            SELECT query_due_at AS due FROM payment WHERE state IN (%s)
                        ) d
                        WHERE due > ? AND due < ?
                        """
                                .formatted(WAITING_STATES))
                .params(
                        abandonedAfter.toMillis() / 1000.0,
                        after.atOffset(ZoneOffset.UTC),
                        before.atOffset(ZoneOffset.UTC))
                .query((row, n) -> Optional.ofNullable(row.getObject(1, OffsetDateTime.class)))
                .single()
                .map(OffsetDateTime::toInstant);
    }

    /**
     * The payments that have waited on a webhook-only PSP fact until {@code
     * now} or longer, on the simulated clock ({@link WebhookWaits}), earliest first.
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    List<UUID> queriesDue(Instant now) {
        return jdbc.sql(
                        """
                        SELECT id FROM payment
                        WHERE state IN (%s) AND query_due_at <= ?
                        ORDER BY query_due_at
                        """
                                .formatted(WAITING_STATES))
                .param(now.atOffset(ZoneOffset.UTC))
                .query(UUID.class)
                .list();
    }

    /**
     * The query at {@code now} found the payment still waiting: it is queried again at {@code at},
     * or never if that is past its rechecks' end; unless it is no longer due at {@code now}, having
     * entered its state anew since it was found due. The caller holds the payment's row lock.
     */
    void queryAgain(UUID paymentId, Instant now, Instant at) {
        jdbc.sql(
                        """
                        UPDATE payment
                        SET query_due_at = CASE WHEN query_until < :at THEN NULL ELSE :at END
                        WHERE id = :id AND query_due_at <= :now
                        """)
                .param("at", utc(at))
                .param("id", paymentId)
                .param("now", utc(now))
                .update();
    }

    /**
     * The payment stops retrying: from <i>retry scheduled</i> to <i>failed</i>, its last attempt
     * failed already. The caller holds the payment's row lock.
     */
    void stopRetrying(UUID paymentId) {
        jdbc.sql("UPDATE payment SET state = ?, retry_at = NULL WHERE id = ?")
                .params(State.FAILED.wireName(), paymentId)
                .update();
        changes().payment(paymentId, State.RETRY_SCHEDULED, State.FAILED);
    }

    /** The payments whose scheduled retry is due at {@code now}, on the simulated clock, earliest first. */
    @Transactional(propagation = Propagation.SUPPORTS)
    List<UUID> retriesDue(Instant now) {
        return jdbc.sql(
                        """
                        SELECT id FROM payment
                        WHERE state = 'retry_scheduled' AND retry_at <= ?
                        ORDER BY retry_at
                        """)
                .param(now.atOffset(ZoneOffset.UTC))
                .query(UUID.class)
                .list();
    }

    /**
     * Locks a payment no one else has locked that waits in <i>created</i> with no attempt open,
     * its last attempt closed uncounted at or before {@code cutoff} on the simulated clock: one
     * the client never retried.
     */
    Optional<UUID> lockNextAbandoned(Instant cutoff) {
        return jdbc.sql(
                        """
                        SELECT p.id FROM payment p
                        WHERE p.state = 'created'
                          AND NOT EXISTS (SELECT 1 FROM attempt a
                                          WHERE a.payment_id = p.id AND a.state = 'created')
                          AND (SELECT max(a.uncounted_at) FROM attempt a WHERE a.payment_id = p.id) <= ?
                        ORDER BY p.created_at
                        LIMIT 1
                        FOR UPDATE OF p SKIP LOCKED
                        """)
                .param(cutoff.atOffset(ZoneOffset.UTC))
                .query(UUID.class)
                .optional();
    }

    /**
     * Cancels a payment left in <i>created</i> with no attempt open: only the payment moves, to
     * <i>canceled</i>. The caller holds the payment's row lock.
     */
    void cancelAbandoned(UUID paymentId) {
        jdbc.sql("UPDATE payment SET state = ? WHERE id = ?")
                .params(State.CANCELED.wireName(), paymentId)
                .update();
        changes().payment(paymentId, State.CREATED, State.CANCELED);
    }

    /** Locks the payment's row until commit, and reads it. */
    Payment lock(UUID paymentId) {
        return jdbc.sql(SELECT_PAYMENT + " WHERE id = ? FOR UPDATE")
                .param(paymentId)
                .query(Payments::payment)
                .single();
    }

    /** Locks the payment's row until commit, and reads it, if there is one. */
    Optional<Payment> lockIfPresent(UUID paymentId) {
        return jdbc.sql(SELECT_PAYMENT + " WHERE id = ? FOR UPDATE")
                .param(paymentId)
                .query(Payments::payment)
                .optional();
    }

    /** Locks the payment an attempt belongs to, and reads the attempt. */
    Optional<Attempt> lockByAttempt(UUID attemptId) {
        Optional<UUID> paymentId =
                jdbc.sql("SELECT payment_id FROM attempt WHERE id = ?")
                        .param(attemptId)
                        .query(UUID.class)
                        .optional();
        paymentId.ifPresent(this::lock);
        return paymentId.flatMap(id -> attempt(attemptId));
    }

    /**
     * Locks the oldest <i>authorized</i> card payment that no one else has locked, and reads its
     * current attempt: what the capture worker captures next. Payments other workers hold are
     * skipped, not waited for.
     */
    Optional<Attempt> lockNextToCapture() {
        return jdbc.sql(
                        """
                        SELECT id FROM payment
                        WHERE state = 'authorized' AND method = 'card'
                        ORDER BY created_at
                        LIMIT 1
                        FOR UPDATE SKIP LOCKED
                        """)
                .query(UUID.class)
                .optional()
                .map(this::currentAttempt);
    }

    /**
     * Locks the payment that has waited longest on Plumb's next move, unchanged and not swept for
     * longer than {@code stuckFor} on the wall clock, that no one else has locked, and marks it
     * swept now: what the sweeper takes up next. A payment waits on Plumb in <i>created</i> with an
     * attempt open, in a state whose PSP call is in flight, and in an unknown-outcome state;
     * unless the sweeper stopped taking it up in the state it is in ({@link #stopSweeping}).
     */
    Optional<UUID> lockNextToSweep(Duration stuckFor) {
        Optional<UUID> next =
                jdbc.sql(
                                """
                                SELECT p.id FROM payment p
                                WHERE p.state IN ('created', 'authorizing', 'authorization_unknown',
                                                  'capturing', 'capture_unknown', 'voiding', 'void_unknown',
                                                  'submitting', 'submit_unknown', 'canceling', 'cancel_unknown')
                                  AND greatest(p.updated_at, coalesce(p.swept_at, p.updated_at))
                                      < now() - make_interval(secs => ?)
                                  AND p.sweep_stopped_in IS DISTINCT FROM p.state
                                  AND (p.state <> 'created'
                                       OR EXISTS (SELECT 1 FROM attempt a
                                                  WHERE a.payment_id = p.id AND a.state = 'created'))
                                ORDER BY p.updated_at
                                LIMIT 1
                                FOR UPDATE OF p SKIP LOCKED
                                """)
                        .param(stuckFor.toMillis() / 1000.0)
                        .query(UUID.class)
                        .optional();
        next.ifPresent(id -> jdbc.sql("UPDATE payment SET swept_at = now() WHERE id = ?").param(id).update());
        return next;
    }

    /**
     * The sweeper stops taking the payment up while it stays in {@code state}: resending its call
     * can't change the PSP's answer. A change to another state lets it take the payment up again.
     * The caller holds the payment's row lock.
     */
    void stopSweeping(UUID paymentId, State state) {
        jdbc.sql("UPDATE payment SET sweep_stopped_in = ? WHERE id = ?")
                .params(state.wireName(), paymentId)
                .update();
    }

    /** The merchant's payment created with this idempotency key, which stays its key for good. */
    @Transactional(propagation = Propagation.SUPPORTS)
    Optional<UUID> paymentIdByKey(String merchantId, String idempotencyKey) {
        return jdbc.sql("SELECT id FROM payment WHERE merchant_id = ? AND idempotency_key = ?")
                .params(merchantId, idempotencyKey)
                .query(UUID.class)
                .optional();
    }

    @Transactional(propagation = Propagation.SUPPORTS)
    Optional<Payment> payment(UUID paymentId) {
        return jdbc.sql(SELECT_PAYMENT + " WHERE id = ?").param(paymentId).query(Payments::payment).optional();
    }

    @Transactional(propagation = Propagation.SUPPORTS)
    Optional<Attempt> attempt(UUID attemptId) {
        return jdbc.sql(SELECT_ATTEMPT + " WHERE id = ?").param(attemptId).query(Payments::attempt).optional();
    }

    @Transactional(propagation = Propagation.SUPPORTS)
    List<Attempt> attempts(UUID paymentId) {
        return jdbc.sql(SELECT_ATTEMPT + " WHERE payment_id = ? ORDER BY number")
                .param(paymentId)
                .query(Payments::attempt)
                .list();
    }

    /** The payment as the payment API shows it: its attempts and amounts. */
    @Transactional(propagation = Propagation.SUPPORTS)
    PaymentSnapshots.PaymentView view(Payment payment) {
        return PaymentSnapshots.view(payment, attempts(payment.id()), Refunds.refunded(jdbc, payment.id()));
    }

    Attempt currentAttempt(UUID paymentId) {
        return attempts(paymentId).getLast();
    }

    /**
     * Moves the payment and its attempt from the attempt's state to {@code to}, and sets when the
     * payment is to be queried if {@code to} waits on a webhook-only PSP fact ({@link WebhookWaits}).
     */
    void transition(Attempt attempt, State to) {
        State from = attempt.state();
        jdbc.sql("UPDATE attempt SET state = ? WHERE id = ?")
                .params(to.wireName(), attempt.id())
                .update();
        Optional<WebhookWaits.Wait> wait =
                WebhookWaits.WAITING.contains(to) ? waitEntering(attempt, to) : Optional.empty();
        jdbc.sql("UPDATE payment SET state = ?, query_due_at = ?, query_until = ? WHERE id = ?")
                .params(
                        to.wireName(),
                        wait.map(w -> utc(w.dueAt())).orElse(null),
                        wait.flatMap(WebhookWaits.Wait::until).map(Payments::utc).orElse(null),
                        attempt.paymentId())
                .update();
        changes().attempt(attempt.paymentId(), attempt.id(), from, to);
        changes().payment(attempt.paymentId(), from, to);
    }

    /** The wait of the attempt's payment entering {@code to}, from the PSP's times for it. */
    private Optional<WebhookWaits.Wait> waitEntering(Attempt attempt, State to) {
        record Row(
                Method method,
                Optional<Instant> authorizedAt,
                Optional<Instant> submittedAt,
                Optional<Instant> succeededAt) {}
        Row row =
                jdbc.sql(
                                """
                                SELECT p.method, a.authorized_at, a.submitted_at, a.succeeded_at
                                FROM attempt a JOIN payment p ON p.id = a.payment_id
                                WHERE a.id = ?
                                """)
                        .param(attempt.id())
                        .query((r, n) -> new Row(
                                Method.fromWireName(r.getString("method")).orElseThrow(),
                                instant(r, "authorized_at"),
                                instant(r, "submitted_at"),
                                instant(r, "succeeded_at")))
                        .single();
        return waits.paymentEntering(
                to,
                row.method(),
                attempt.psp(),
                new WebhookWaits.PspTimes(row.authorizedAt(), row.submittedAt(), row.succeededAt()));
    }

    private static Optional<Instant> instant(ResultSet row, String column) throws SQLException {
        return Optional.ofNullable(row.getObject(column, OffsetDateTime.class)).map(OffsetDateTime::toInstant);
    }

    private static OffsetDateTime utc(Instant at) {
        return at.atOffset(ZoneOffset.UTC);
    }

    /**
     * Routes the attempt to {@code psp} (T2), which every later call on it goes to. It never
     * changes after.
     */
    void route(Attempt attempt, String psp) {
        int updated =
                jdbc.sql("UPDATE attempt SET psp = ? WHERE id = ? AND psp IS NULL")
                        .params(psp, attempt.id())
                        .update();
        if (updated != 1) {
            throw new IllegalStateException("attempt " + attempt.id() + " is already routed");
        }
    }

    /** Commits the attempt's risk outcome (T2). It never changes after. */
    void commitRiskOutcome(Attempt attempt, RiskOutcome outcome) {
        int updated =
                jdbc.sql(
                                """
                                UPDATE attempt
                                SET risk_outcome = ?, risk_fallback = ?, risk_rule_set = ?,
                                    risk_fallback_policy = ?, risk_reason = ?, risk_reason_codes = ?
                                WHERE id = ? AND risk_outcome IS NULL
                                """)
                        .params(
                                outcome.value().wireName(),
                                outcome.fallback(),
                                outcome.ruleSet(),
                                outcome.fallbackPolicy(),
                                outcome.reason(),
                                outcome.reasonCodes().toArray(new String[0]),
                                attempt.id())
                        .update();
        if (updated != 1) {
            throw new IllegalStateException("attempt " + attempt.id() + " already has a risk outcome");
        }
    }

    /**
     * The PSP accepted the ACH debit at {@code submittedAt}, on the simulated clock, under {@code
     * pspReference}: its settlement counts from then.
     */
    void submitted(Attempt attempt, String pspReference, Instant submittedAt) {
        jdbc.sql("UPDATE attempt SET psp_reference = ?, submitted_at = ? WHERE id = ?")
                .params(pspReference, utc(submittedAt), attempt.id())
                .update();
    }

    /**
     * The PSP reported the ACH debit succeeded at {@code succeededAt}, on the simulated clock,
     * whether by webhook or in a status query's answer: its return wait counts from then.
     */
    void succeeded(Attempt attempt, Instant succeededAt) {
        jdbc.sql("UPDATE attempt SET succeeded_at = ? WHERE id = ?")
                .params(utc(succeededAt), attempt.id())
                .update();
    }

    /**
     * The PSP authorized {@code amount} at {@code authorizedAt}, on the simulated clock, under
     * {@code pspReference}: the authorization expires from then.
     */
    void authorized(Attempt attempt, String pspReference, long amount, Instant authorizedAt) {
        jdbc.sql("UPDATE attempt SET psp_reference = ?, authorized_amount = ?, authorized_at = ? WHERE id = ?")
                .params(pspReference, amount, utc(authorizedAt), attempt.id())
                .update();
    }

    void captured(Attempt attempt, long amount) {
        jdbc.sql("UPDATE attempt SET captured_amount = ? WHERE id = ?")
                .params(amount, attempt.id())
                .update();
    }

    /** Raises the payment's version by {@code by}, and marks it changed now: the new version. */
    private long raiseVersion(UUID paymentId, int by) {
        return jdbc.sql(
                        "UPDATE payment SET version = version + ?, updated_at = now() WHERE id = ? RETURNING version")
                .params(by, paymentId)
                .query(Long.class)
                .single();
    }

    /** The payment states that wait on a webhook-only PSP fact, as a SQL list. */
    private static final String WAITING_STATES =
            String.join(", ", WebhookWaits.WAITING.stream().map(s -> "'" + s.wireName() + "'").toList());

    private static final String SELECT_PAYMENT =
            """
            SELECT id, merchant_id, idempotency_key, method, amount, psp_token, invoice_reference,
                   payer, payment_method, state, version
            FROM payment
            """;

    private static final String SELECT_ATTEMPT =
            """
            SELECT id, payment_id, number, psp, state, risk_outcome, risk_fallback, risk_rule_set,
                   risk_fallback_policy, risk_reason, risk_reason_codes, psp_reference, authorized_amount,
                   captured_amount, uncounted_reason
            FROM attempt
            """;

    private static Payment payment(ResultSet row, int n) throws SQLException {
        return new Payment(
                row.getObject("id", UUID.class),
                row.getString("merchant_id"),
                row.getString("idempotency_key"),
                Method.fromWireName(row.getString("method")).orElseThrow(),
                row.getLong("amount"),
                row.getString("psp_token"),
                row.getString("invoice_reference"),
                PayerContext.payer(row.getString("payer")),
                PayerContext.paymentMethod(row.getString("payment_method")),
                State.fromWireName(row.getString("state")),
                row.getLong("version"));
    }

    private static Attempt attempt(ResultSet row, int n) throws SQLException {
        String value = row.getString("risk_outcome");
        Optional<RiskOutcome> outcome =
                value == null
                        ? Optional.empty()
                        : Optional.of(
                                new RiskOutcome(
                                        RiskDecision.valueOf(value.toUpperCase()),
                                        row.getBoolean("risk_fallback"),
                                        row.getString("risk_rule_set"),
                                        row.getString("risk_fallback_policy"),
                                        row.getString("risk_reason"),
                                        codes(row.getArray("risk_reason_codes"))));
        return new Attempt(
                row.getObject("id", UUID.class),
                row.getObject("payment_id", UUID.class),
                row.getInt("number"),
                row.getString("psp"),
                State.fromWireName(row.getString("state")),
                outcome,
                Optional.ofNullable(row.getString("psp_reference")),
                row.getLong("authorized_amount"),
                row.getLong("captured_amount"),
                Optional.ofNullable(row.getString("uncounted_reason")));
    }

    private static List<String> codes(java.sql.Array array) throws SQLException {
        return array == null ? List.of() : List.of((String[]) array.getArray());
    }
}
