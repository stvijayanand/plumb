package plumb.orchestrator;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Refunding a payment (#102): money going back to the payer, as its own record. T1 claims the
 * idempotency key, locks the payment's row and, if the refund is allowed, inserts it
 * <i>requested</i>; the PSP refund, keyed {@code <refund id>:refund}; T3 applies the PSP's answer
 * through the apply-PSP-fact function, which records the refund through the ledger once the PSP
 * confirms it, and saves the response: 201 once the refund is <i>succeeded</i> or <i>failed</i>,
 * else 202 with it still <i>requested</i> (an ACH refund the PSP has accepted, waiting for its
 * success) or <i>refund unknown</i> if the PSP gave no answer that says what happened, which a PSP
 * fact or the {@link Sweeper} resolves.
 *
 * <p>A refund is allowed from a <i>captured</i> card payment, partial and repeated up to the
 * captured amount, or a <i>succeeded</i> ACH payment, for the full amount and once only (design
 * doc section 6). What counts against that is every refund but one that failed before it posted.
 * Anything else is a command the state machine rejects: a 409 {@code payment_not_refundable},
 * whose reason is the payment's state, {@code refund_exceeds_captured}, {@code already_refunded} or
 * {@code partial_refund_not_supported}, saved like any business 4xx (ADR 0007), and nothing else
 * changes. The payment's row lock serialises refunds of one payment, so two refunds with different
 * keys can't both take the last of what can be refunded.
 *
 * <p>A request that takes over a key whose lock has run out resumes the refund the key made: in
 * <i>requested</i> or <i>refund unknown</i> it resends the refund with the same PSP key; in any
 * later state it builds the response from the refund and saves it. A refund keeps its key for
 * good: once the key's record is purged, a request with it is a 409 {@code idempotency_key_expired}
 * that names the refund. A Postgres stall in T1 fails the request with a retryable 503 that saves
 * nothing.
 */
@Component
class RefundPayment {

    private static final Logger log = LoggerFactory.getLogger(RefundPayment.class);

    /** The endpoint a refund's idempotency record names, for its payment. */
    static String endpoint(UUID paymentId) {
        return "POST /payments/" + paymentId + "/refunds";
    }

    /** A refund request, from an authenticated merchant, for {@code amount} cents. */
    record Request(String merchantId, UUID paymentId, String idempotencyKey, byte[] requestHash, long amount) {}

    /** How T1 ended: with an answer already, or with the refund to send. */
    private sealed interface Start {

        record Answered(Reply reply) implements Start {}

        /** The request goes on with the refund, its key locked until {@code lockedUntil}. */
        record Resume(UUID refundId, OffsetDateTime lockedUntil) implements Start {}
    }

    private final TransactionTemplate transactions;
    private final IdempotencyRecords idempotency;
    private final Payments payments;
    private final Refunds refunds;
    private final PspCalls pspCalls;
    private final RequestCommits requestCommits;
    private final JsonMapper json;

    RefundPayment(
            TransactionTemplate transactions,
            IdempotencyRecords idempotency,
            Payments payments,
            Refunds refunds,
            PspCalls pspCalls,
            RequestCommits requestCommits,
            JsonMapper json) {
        this.transactions = transactions;
        this.idempotency = idempotency;
        this.payments = payments;
        this.refunds = refunds;
        this.pspCalls = pspCalls;
        this.requestCommits = requestCommits;
        this.json = json;
    }

    Reply refund(Request request) {
        Start start;
        try {
            start = transactions.execute(status -> begin(request, status));
        } catch (RuntimeException e) {
            if (!DatabaseStalls.isStall(e)) {
                throw e;
            }
            // T1 rolled back: no lock was taken and no refund was made.
            log.warn("Postgres stalled refunding payment {}", request.paymentId(), e);
            return new Reply(503, json.writeValueAsString(ApiError.SERVICE_UNAVAILABLE), true);
        }
        Start.Resume resume;
        switch (start) {
            case Start.Answered answered -> {
                return answered.reply();
            }
            case Start.Resume r -> resume = r;
        }

        // The PSP call, keyed <refund id>:refund: a resend after a takeover reuses the key.
        Refunds.Refund before = refunds.refund(resume.refundId()).orElseThrow();
        Optional<PspResult> result = pspCalls.send(before);

        // T3: apply the PSP's answer and save the response built from the refund as it stands.
        // A Postgres stall here is retried, then left to a replay or the sweeper.
        Optional<Reply> answered =
                requestCommits.afterPsp(
                        status -> {
                            result.ifPresent(r -> pspCalls.apply(before, r));
                            Refunds.Refund refund = refunds.lock(before.id()).orElseThrow();
                            int code = refund.state().inFlight() ? 202 : 201;
                            IdempotencyRecords.Claim.Completed saved =
                                    idempotency.complete(
                                            request.merchantId(), request.idempotencyKey(), code, view(refund));
                            return new Reply(saved.code(), saved.body());
                        });
        if (answered.isEmpty()) {
            requestCommits.release(request.merchantId(), request.idempotencyKey(), resume.lockedUntil());
            return new Reply(503, json.writeValueAsString(ApiError.SERVICE_UNAVAILABLE), true);
        }
        return answered.get();
    }

    /** T1: claims the key and, under the payment's row lock, requests the refund, or answers. */
    private Start begin(Request request, TransactionStatus status) {
        IdempotencyRecords.Claim claim =
                idempotency.claim(
                        request.merchantId(),
                        request.idempotencyKey(),
                        endpoint(request.paymentId()),
                        request.requestHash());
        return switch (claim) {
            case IdempotencyRecords.Claim.Completed saved ->
                    new Start.Answered(new Reply(saved.code(), saved.body()));
            case IdempotencyRecords.Claim.InProgress inProgress ->
                    new Start.Answered(error(409, "request_in_progress", null, true));
            case IdempotencyRecords.Claim.Reused reused ->
                    new Start.Answered(error(422, "idempotency_key_reused", null, false));
            case IdempotencyRecords.Claim.TakenOver takenOver ->
                    // T1 names the refund in the same transaction as its claim.
                    new Start.Resume(UUID.fromString(takenOver.resourceId()), takenOver.lockedUntil());
            case IdempotencyRecords.Claim.Claimed claimed -> {
                Optional<Payments.Payment> found =
                        payments.lockIfPresent(request.paymentId())
                                .filter(p -> p.merchantId().equals(request.merchantId()));
                if (found.isEmpty()) {
                    // Not the merchant's payment: save nothing, so the key can be used again.
                    status.setRollbackOnly();
                    yield new Start.Answered(error(404, "not_found", null, false));
                }
                Payments.Payment payment = found.get();
                Optional<UUID> existing = refunds.refundIdByKey(payment.id(), request.idempotencyKey());
                if (existing.isPresent()) {
                    // The key's record was purged, but the refund keeps its key for good: save
                    // nothing and refund nothing.
                    status.setRollbackOnly();
                    yield new Start.Answered(
                            new Reply(
                                    409,
                                    json.writeValueAsString(
                                            ApiError.forRefund("idempotency_key_expired", existing.get())),
                                    false));
                }
                Payments.Attempt captured = payments.currentAttempt(payment.id());
                Optional<String> rejected = whyNot(payment, captured, request.amount());
                if (rejected.isPresent()) {
                    // A command the state machine rejects: saved, and nothing else changes.
                    Reply reply = error(409, "payment_not_refundable", rejected.get(), false);
                    IdempotencyRecords.Claim.Completed saved =
                            idempotency.complete(
                                    request.merchantId(), request.idempotencyKey(), reply.status(), reply.body());
                    yield new Start.Answered(new Reply(saved.code(), saved.body()));
                }
                Refunds.Refund refund = refunds.request(captured, request.idempotencyKey(), request.amount());
                idempotency.resource(request.merchantId(), request.idempotencyKey(), refund.id().toString());
                yield new Start.Resume(refund.id(), claimed.lockedUntil());
            }
        };
    }

    /**
     * Why the payment can't be refunded {@code amount} now, if it can't: its state, or what earlier
     * refunds leave. The caller holds the payment's row lock.
     */
    private Optional<String> whyNot(Payments.Payment payment, Payments.Attempt captured, long amount) {
        State refundableFrom = payment.method() == Method.CARD ? State.CAPTURED : State.SUCCEEDED;
        if (payment.state() != refundableFrom) {
            return Optional.of(payment.state().wireName());
        }
        long counted =
                refunds.refunds(payment.id()).stream()
                        .filter(Refunds.Refund::counts)
                        .mapToLong(Refunds.Refund::amount)
                        .sum();
        return switch (payment.method()) {
            case CARD ->
                    amount > captured.capturedAmount() - counted
                            ? Optional.of("refund_exceeds_captured")
                            : Optional.empty();
            case ACH -> {
                if (counted > 0) {
                    yield Optional.of("already_refunded");
                }
                yield amount != captured.capturedAmount()
                        ? Optional.of("partial_refund_not_supported")
                        : Optional.empty();
            }
        };
    }

    private String view(Refunds.Refund refund) {
        return json.writeValueAsString(PaymentSnapshots.RefundView.of(refund));
    }

    private Reply error(int status, String error, String reason, boolean retryable) {
        return new Reply(status, json.writeValueAsString(new ApiError(error, reason, null)), retryable);
    }
}
