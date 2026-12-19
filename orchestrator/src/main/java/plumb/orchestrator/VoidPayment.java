package plumb.orchestrator;

import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Voiding a card payment (#95): a merchant releases an authorization it no longer wants. T1 claims
 * the idempotency key, locks the payment's row and, if it is a card payment <i>authorized</i> or
 * <i>in review</i> (#100), commits it to <i>voiding</i>; the PSP void, keyed {@code <attempt
 * id>:void}; T3 applies the PSP's answer through the apply-PSP-fact function, which records the
 * ledger's void, and saves the response: 200 once <i>voided</i>, else 202 with the payment still
 * <i>voiding</i>, or <i>void unknown</i> if the PSP gave no answer that says what happened (#101),
 * which a PSP fact or the {@link Sweeper} resolves.
 *
 * <p>A void from any other state is a command the state machine rejects (design doc section 6):
 * a 409 {@code payment_not_voidable}, saved like any business 4xx (ADR 0007), and nothing else
 * changes. The payment's row lock decides a void racing the capture worker: whichever commits its
 * move out of <i>authorized</i> first goes on, and the other finds the payment gone from it, so the
 * pending entry gets exactly one closing entry.
 *
 * <p>A request that takes over a key whose lock has run out resumes the payment from its state:
 * in <i>voiding</i> or <i>void unknown</i> it resends the void with the same PSP key; in any later
 * state it builds the response from the payment and saves it. A Postgres stall in T1 rolls it back
 * and fails the request with a retryable 503 that saves nothing.
 */
@Component
class VoidPayment {

    private static final Logger log = LoggerFactory.getLogger(VoidPayment.class);

    /** The states a card payment can be voided from: the PSP holds its authorization, uncaptured. */
    private static final Set<State> VOIDABLE = EnumSet.of(State.AUTHORIZED, State.IN_REVIEW);

    /** The states a void waits in for the PSP: the response is then a 202. */
    private static final Set<State> IN_FLIGHT = EnumSet.of(State.VOIDING, State.VOID_UNKNOWN);

    /** The endpoint a void's idempotency record names, for its payment. */
    static String endpoint(UUID paymentId) {
        return "POST /payments/" + paymentId + "/void";
    }

    /** A void request, from an authenticated merchant. */
    record Request(String merchantId, UUID paymentId, String idempotencyKey, byte[] requestHash) {}

    /** How T1 ended: with an answer already, or with the payment to void. */
    private sealed interface Start {

        record Answered(Reply reply) implements Start {}

        /** The request goes on with the key, locked until {@code lockedUntil}. */
        record Resume(OffsetDateTime lockedUntil) implements Start {}
    }

    private final TransactionTemplate transactions;
    private final IdempotencyRecords idempotency;
    private final Payments payments;
    private final PspCalls pspCalls;
    private final RequestCommits requestCommits;
    private final JsonMapper json;

    VoidPayment(
            TransactionTemplate transactions,
            IdempotencyRecords idempotency,
            Payments payments,
            PspCalls pspCalls,
            RequestCommits requestCommits,
            JsonMapper json) {
        this.transactions = transactions;
        this.idempotency = idempotency;
        this.payments = payments;
        this.pspCalls = pspCalls;
        this.requestCommits = requestCommits;
        this.json = json;
    }

    Reply voidPayment(Request request) {
        Start start;
        try {
            start = transactions.execute(status -> begin(request, status));
        } catch (RuntimeException e) {
            if (!DatabaseStalls.isStall(e)) {
                throw e;
            }
            // T1 rolled back: no lock was taken and the payment is unchanged.
            log.warn("Postgres stalled voiding payment {}", request.paymentId(), e);
            return new Reply(503, json.writeValueAsString(ApiError.SERVICE_UNAVAILABLE), true);
        }
        Start.Resume resume;
        switch (start) {
            case Start.Answered answered -> {
                return answered.reply();
            }
            case Start.Resume r -> resume = r;
        }

        // The PSP call, keyed <attempt id>:void: a resend after a takeover reuses the key.
        Payments.Payment before = payments.payment(request.paymentId()).orElseThrow();
        Payments.Attempt attempt = payments.attempts(request.paymentId()).getLast();
        Optional<PspResult> result =
                IN_FLIGHT.contains(attempt.state()) ? pspCalls.send(before, attempt) : Optional.empty();

        // T3: apply the PSP's answer and save the response built from the payment as it stands.
        // A Postgres stall here is retried, then left to a replay or the sweeper (row 22).
        Optional<Reply> answered =
                requestCommits.afterPsp(
                        status -> {
                            result.ifPresent(r -> pspCalls.apply(attempt, r));
                            Payments.Payment payment = payments.lock(request.paymentId());
                            int code = IN_FLIGHT.contains(payment.state()) ? 202 : 200;
                            IdempotencyRecords.Claim.Completed saved =
                                    idempotency.complete(
                                            request.merchantId(), request.idempotencyKey(), code, view(payment));
                            return new Reply(saved.code(), saved.body());
                        });
        if (answered.isEmpty()) {
            requestCommits.release(request.merchantId(), request.idempotencyKey(), resume.lockedUntil());
            return new Reply(503, json.writeValueAsString(ApiError.SERVICE_UNAVAILABLE), true);
        }
        return answered.get();
    }

    /**
     * T1: claims the key and, under the payment's row lock, moves a card payment <i>authorized</i>
     * or <i>in review</i> to <i>voiding</i>, or answers.
     */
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
            case IdempotencyRecords.Claim.TakenOver takenOver -> new Start.Resume(takenOver.lockedUntil());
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
                if (payment.method() != Method.CARD || !VOIDABLE.contains(payment.state())) {
                    // A command the state machine rejects: saved, and nothing else changes.
                    Reply rejected =
                            error(409, "payment_not_voidable", payment.state().wireName(), false);
                    IdempotencyRecords.Claim.Completed saved =
                            idempotency.complete(
                                    request.merchantId(),
                                    request.idempotencyKey(),
                                    rejected.status(),
                                    rejected.body());
                    yield new Start.Answered(new Reply(saved.code(), saved.body()));
                }
                payments.transition(payments.currentAttempt(payment.id()), State.VOIDING);
                idempotency.resource(
                        request.merchantId(), request.idempotencyKey(), payment.id().toString());
                yield new Start.Resume(claimed.lockedUntil());
            }
        };
    }

    private String view(Payments.Payment payment) {
        return json.writeValueAsString(PaymentSnapshots.view(payment, payments.attempts(payment.id())));
    }

    private Reply error(int status, String error, String reason, boolean retryable) {
        return new Reply(status, json.writeValueAsString(new ApiError(error, reason, null)), retryable);
    }
}
