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
 * Canceling a payment: a merchant stops a scheduled retry (#103), or an ACH debit the bank is still
 * processing (#98). A payment of either method in <i>retry scheduled</i> moves to <i>failed</i> in
 * T1, with no PSP call, and the response is 200 with the payment. For an ACH debit, T1 claims
 * the idempotency key, locks the payment's row and, if it is a <i>processing</i> ACH payment,
 * commits it to <i>canceling</i>; the PSP cancel, keyed {@code <attempt id>:cancel}; T3 applies the
 * PSP's answer and saves the response:
 *
 * <ul>
 *   <li><i>canceled</i>, applied through the apply-PSP-fact function: 200 with the payment. Nothing
 *       was ever posted, so nothing is.
 *   <li>{@code too_late_to_cancel}, once the PSP has locked the debit: back to <i>processing</i>
 *       and a 409 {@code payment_not_cancelable}, reason {@code too_late_to_cancel}. The debit goes
 *       on, and its fact moves the payment on as usual. If that fact was applied while the cancel
 *       was in flight (<i>canceling</i> to <i>succeeded</i> or <i>failed</i>), T3 leaves the
 *       payment where the fact put it.
 *   <li>no answer that says what happened: 202 with the payment <i>cancel unknown</i> (#101), which
 *       a PSP fact or the {@link Sweeper} resolves.
 *   <li>anything else (the debit failed meanwhile, say): 202 with the payment still
 *       <i>canceling</i>, until the PSP's fact moves it on.
 * </ul>
 *
 * <p>A cancel from any other state is a command the state machine rejects (design doc section 6):
 * a 409 {@code payment_not_cancelable} naming the state, saved like any business 4xx (ADR 0007),
 * and nothing else changes.
 *
 * <p>A request that takes over a key whose lock has run out resumes the payment from its state: in
 * <i>canceling</i> or <i>cancel unknown</i> it resends the cancel with the same PSP key; in any
 * later state it builds the response from the payment and saves it. A Postgres stall in T1 rolls it
 * back and fails the request with a retryable 503 that saves nothing.
 */
@Component
class CancelPayment {

    private static final Logger log = LoggerFactory.getLogger(CancelPayment.class);

    /** The states a cancel waits in for the PSP: the response is then a 202. */
    private static final Set<State> IN_FLIGHT = EnumSet.of(State.CANCELING, State.CANCEL_UNKNOWN);

    /** The endpoint a cancel's idempotency record names, for its payment. */
    static String endpoint(UUID paymentId) {
        return "POST /payments/" + paymentId + "/cancel";
    }

    /** A cancel request, from an authenticated merchant. */
    record Request(String merchantId, UUID paymentId, String idempotencyKey, byte[] requestHash) {}

    /** How T1 ended: with an answer already, or with the payment to cancel. */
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

    CancelPayment(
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

    Reply cancel(Request request) {
        Start start;
        try {
            start = transactions.execute(status -> begin(request, status));
        } catch (RuntimeException e) {
            if (!DatabaseStalls.isStall(e)) {
                throw e;
            }
            // T1 rolled back: no lock was taken and the payment is unchanged.
            log.warn("Postgres stalled canceling payment {}", request.paymentId(), e);
            return new Reply(503, json.writeValueAsString(ApiError.SERVICE_UNAVAILABLE), true);
        }
        Start.Resume resume;
        switch (start) {
            case Start.Answered answered -> {
                return answered.reply();
            }
            case Start.Resume r -> resume = r;
        }

        // The PSP call, keyed <attempt id>:cancel: a resend after a takeover reuses the key.
        Payments.Payment before = payments.payment(request.paymentId()).orElseThrow();
        Payments.Attempt attempt = payments.attempts(request.paymentId()).getLast();
        Optional<PspResult> result =
                IN_FLIGHT.contains(attempt.state()) ? pspCalls.send(before, attempt) : Optional.empty();

        // T3: apply the PSP's answer and save the response built from the payment as it stands.
        // A Postgres stall here is retried, then left to a replay or the sweeper (row 22).
        Optional<Reply> answered =
                requestCommits.afterPsp(
                        status -> {
                            // Too late: back to processing, unless a fact moved the payment on meanwhile.
                            result.ifPresent(r -> pspCalls.apply(attempt, r));
                            boolean tooLate =
                                    result.filter(
                                                    r ->
                                                            r instanceof PspResult.Rejected rejected
                                                                    && PspGateway.TOO_LATE_TO_CANCEL.equals(rejected.reason()))
                                            .isPresent();
                            Payments.Payment payment = payments.lock(request.paymentId());
                            Reply reply;
                            if (tooLate) {
                                reply = error(409, "payment_not_cancelable", PspGateway.TOO_LATE_TO_CANCEL, false);
                            } else {
                                int code = IN_FLIGHT.contains(payment.state()) ? 202 : 200;
                                reply = new Reply(code, view(payment));
                            }
                            IdempotencyRecords.Claim.Completed saved =
                                    idempotency.complete(
                                            request.merchantId(), request.idempotencyKey(), reply.status(), reply.body());
                            return new Reply(saved.code(), saved.body());
                        });
        if (answered.isEmpty()) {
            requestCommits.release(request.merchantId(), request.idempotencyKey(), resume.lockedUntil());
            return new Reply(503, json.writeValueAsString(ApiError.SERVICE_UNAVAILABLE), true);
        }
        return answered.get();
    }

    /**
     * T1: claims the key and, under the payment's row lock, moves a <i>processing</i> ACH payment
     * to <i>canceling</i>, or answers: a payment in <i>retry scheduled</i> has failed.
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
                if (payment.state() == State.RETRY_SCHEDULED) {
                    // Either method: the retry stops and the payment fails. No PSP call.
                    payments.stopRetrying(payment.id());
                    idempotency.resource(
                            request.merchantId(), request.idempotencyKey(), payment.id().toString());
                    yield new Start.Answered(save(request, new Reply(200, view(payments.lock(payment.id())))));
                }
                if (payment.method() != Method.ACH || payment.state() != State.PROCESSING) {
                    // A command the state machine rejects: saved, and nothing else changes.
                    yield new Start.Answered(
                            save(request, error(409, "payment_not_cancelable", payment.state().wireName(), false)));
                }
                payments.transition(payments.currentAttempt(payment.id()), State.CANCELING);
                idempotency.resource(
                        request.merchantId(), request.idempotencyKey(), payment.id().toString());
                yield new Start.Resume(claimed.lockedUntil());
            }
        };
    }

    /** Saves the reply as the key's response: the response saved, which is the one answered. */
    private Reply save(Request request, Reply reply) {
        IdempotencyRecords.Claim.Completed saved =
                idempotency.complete(request.merchantId(), request.idempotencyKey(), reply.status(), reply.body());
        return new Reply(saved.code(), saved.body());
    }

    private String view(Payments.Payment payment) {
        return json.writeValueAsString(payments.view(payment));
    }

    private Reply error(int status, String error, String reason, boolean retryable) {
        return new Reply(status, json.writeValueAsString(new ApiError(error, reason, null)), retryable);
    }
}
