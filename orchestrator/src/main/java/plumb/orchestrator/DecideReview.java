package plumb.orchestrator;

import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * An analyst's decision on a payment <i>in review</i> (#100), through the admin API. T1 claims the
 * idempotency key, locks the payment's row and applies the decision:
 *
 * <ul>
 *   <li>a card, approved: <i>authorized</i>, and the capture worker captures it. No PSP call.
 *   <li>a card, declined: <i>voiding</i>, then the PSP void, keyed {@code <attempt id>:void}.
 *   <li>an ACH payment, approved: <i>submitting</i>, then the PSP submit, keyed {@code <attempt
 *       id>:submit}.
 *   <li>an ACH payment, declined: <i>canceled</i>. Nothing reached the PSP, so no PSP call.
 * </ul>
 *
 * <p>T3 applies the PSP's answer through the apply-PSP-fact function and saves the response: 200
 * with the payment, or 202 while it waits in <i>voiding</i> or <i>submitting</i>. There is no review
 * SLA timer (Phase 4).
 *
 * <p>A decision on a payment not in review is a command the state machine rejects: a 409 {@code
 * payment_not_in_review} naming the state, saved like any business 4xx (ADR 0007), and nothing else
 * changes. The admin API has no merchant, so a decision's key is the payment's merchant's: unique
 * per merchant like every key, under an endpoint of its own.
 *
 * <p>A request that takes over a key whose lock has run out resumes from the payment's state: in
 * <i>voiding</i> or <i>submitting</i> it resends with the same PSP key; in any other state it builds
 * the response from the payment and saves it. A Postgres stall in T1 rolls it back and fails the
 * request with a retryable 503 that saves nothing; so does one in the lookup before it. Unknown outcomes (#101) come with their ticket;
 * until then any other PSP answer leaves the payment where it is.
 */
@Component
class DecideReview {

    private static final Logger log = LoggerFactory.getLogger(DecideReview.class);

    /** An analyst's decision. */
    enum Decision {
        APPROVE,
        DECLINE;

        static Optional<Decision> fromWireName(String name) {
            for (Decision decision : values()) {
                if (decision.name().toLowerCase().equals(name)) {
                    return Optional.of(decision);
                }
            }
            return Optional.empty();
        }
    }

    /** The endpoint a decision's idempotency record names, for its payment. */
    static String endpoint(UUID paymentId) {
        return "POST /admin/payments/" + paymentId + "/review-decision";
    }

    /** A valid decision request. */
    record Request(UUID paymentId, String idempotencyKey, byte[] requestHash, Decision decision) {}

    /** How T1 ended: with an answer already, or with the payment to go on with. */
    private sealed interface Start {

        record Answered(Reply reply) implements Start {}

        record Resume() implements Start {}
    }

    private final TransactionTemplate transactions;
    private final IdempotencyRecords idempotency;
    private final Payments payments;
    private final PspFacts facts;
    private final PspGateway psps;
    private final JsonMapper json;

    DecideReview(
            TransactionTemplate transactions,
            IdempotencyRecords idempotency,
            Payments payments,
            PspFacts facts,
            PspGateway psps,
            JsonMapper json) {
        this.transactions = transactions;
        this.idempotency = idempotency;
        this.payments = payments;
        this.facts = facts;
        this.psps = psps;
        this.json = json;
    }

    Reply decide(Request request) {
        Optional<String> merchantId;
        Start start;
        try {
            // The key's scope: the payment's merchant. An unknown payment saves nothing.
            merchantId = payments.payment(request.paymentId()).map(Payments.Payment::merchantId);
            if (merchantId.isEmpty()) {
                return error(404, "not_found", null);
            }
            start = transactions.execute(status -> begin(merchantId.get(), request, status));
        } catch (RuntimeException e) {
            if (!DatabaseStalls.isStall(e)) {
                throw e;
            }
            // T1 rolled back: no lock was taken and the payment is unchanged.
            log.warn("Postgres stalled deciding on payment {}", request.paymentId(), e);
            return new Reply(503, json.writeValueAsString(ApiError.SERVICE_UNAVAILABLE), true);
        }
        if (start instanceof Start.Answered answered) {
            return answered.reply();
        }

        // The PSP call the decision asks for: a resend after a takeover reuses the key.
        Payments.Payment before = payments.payment(request.paymentId()).orElseThrow();
        Payments.Attempt attempt = payments.attempts(request.paymentId()).getLast();
        String attemptId = attempt.id().toString();
        Optional<PspResult> result =
                switch (attempt.state()) {
                    case VOIDING -> Optional.of(psps.voidAuthorization(attempt.psp(), attemptId));
                    case SUBMITTING ->
                            Optional.of(
                                    psps.submitAch(
                                            attempt.psp(), attemptId, before.amount(), before.pspToken()));
                    default -> Optional.empty();
                };

        // T3: apply the PSP's answer and save the response built from the payment as it stands.
        return transactions.execute(
                status -> {
                    result.ifPresent(
                            r -> {
                                switch (r) {
                                    case PspResult.Completed completed -> facts.apply(completed.fact());
                                    case PspResult.Pending pending -> facts.apply(pending.fact());
                                    default ->
                                            log.warn(
                                                    "PSP call for attempt {} after review answered {}; left {}",
                                                    attemptId,
                                                    r,
                                                    attempt.state().wireName());
                                }
                            });
                    Payments.Payment payment = payments.lock(request.paymentId());
                    return save(merchantId.get(), request, payment);
                });
    }

    /** T1: claims the key and, under the payment's row lock, applies the decision, or answers. */
    private Start begin(String merchantId, Request request, TransactionStatus status) {
        IdempotencyRecords.Claim claim =
                idempotency.claim(
                        merchantId,
                        request.idempotencyKey(),
                        endpoint(request.paymentId()),
                        request.requestHash());
        return switch (claim) {
            case IdempotencyRecords.Claim.Completed saved ->
                    new Start.Answered(new Reply(saved.code(), saved.body()));
            case IdempotencyRecords.Claim.InProgress inProgress ->
                    new Start.Answered(error(409, "request_in_progress", null, true));
            case IdempotencyRecords.Claim.Reused reused ->
                    new Start.Answered(error(422, "idempotency_key_reused", null));
            case IdempotencyRecords.Claim.TakenOver takenOver -> new Start.Resume();
            case IdempotencyRecords.Claim.Claimed claimed -> {
                Payments.Payment payment = payments.lock(request.paymentId());
                if (payment.state() != State.IN_REVIEW) {
                    // A command the state machine rejects: saved, and nothing else changes.
                    Reply rejected = error(409, "payment_not_in_review", payment.state().wireName());
                    IdempotencyRecords.Claim.Completed saved =
                            idempotency.complete(
                                    merchantId, request.idempotencyKey(), rejected.status(), rejected.body());
                    yield new Start.Answered(new Reply(saved.code(), saved.body()));
                }
                State next = next(payment.method(), request.decision());
                payments.transition(payments.currentAttempt(payment.id()), next);
                idempotency.resource(merchantId, request.idempotencyKey(), payment.id().toString());
                if (next == State.AUTHORIZED || next == State.CANCELED) {
                    // No PSP call: the decision is done.
                    yield new Start.Answered(save(merchantId, request, payments.lock(payment.id())));
                }
                yield new Start.Resume();
            }
        };
    }

    /** The state a decision moves a payment of {@code method} in review to (design doc section 6). */
    private static State next(Method method, Decision decision) {
        return switch (method) {
            case CARD -> decision == Decision.APPROVE ? State.AUTHORIZED : State.VOIDING;
            case ACH -> decision == Decision.APPROVE ? State.SUBMITTING : State.CANCELED;
        };
    }

    /**
     * Saves the response for the payment as it stands: 202 while it waits for the PSP in
     * <i>voiding</i> or <i>submitting</i>, else 200.
     */
    private Reply save(String merchantId, Request request, Payments.Payment payment) {
        int code = payment.state() == State.VOIDING || payment.state() == State.SUBMITTING ? 202 : 200;
        String body =
                json.writeValueAsString(PaymentSnapshots.view(payment, payments.attempts(payment.id())));
        IdempotencyRecords.Claim.Completed saved =
                idempotency.complete(merchantId, request.idempotencyKey(), code, body);
        return new Reply(saved.code(), saved.body());
    }

    private Reply error(int status, String error, String reason) {
        return error(status, error, reason, false);
    }

    private Reply error(int status, String error, String reason, boolean retryable) {
        return new Reply(status, json.writeValueAsString(new ApiError(error, reason, null)), retryable);
    }
}
