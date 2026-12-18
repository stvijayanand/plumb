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
 * Canceling an ACH payment (#98): a merchant stops a debit the bank is still processing. T1 claims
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
 *   <li>anything else: 202 with the payment still <i>canceling</i>. Unknown outcomes (#101) come
 *       with their ticket.
 * </ul>
 *
 * <p>A cancel from any other state is a command the state machine rejects (design doc section 6):
 * a 409 {@code payment_not_cancelable} naming the state, saved like any business 4xx (ADR 0007),
 * and nothing else changes. Cancel from <i>retry scheduled</i> comes with automatic retries (#103).
 *
 * <p>A request that takes over a key whose lock has run out resumes the payment from its state: in
 * <i>canceling</i> it resends the cancel with the same PSP key; in any later state it builds the
 * response from the payment and saves it. A Postgres stall in T1 rolls it back and fails the
 * request with a retryable 503 that saves nothing.
 */
@Component
class CancelPayment {

    private static final Logger log = LoggerFactory.getLogger(CancelPayment.class);

    /** The endpoint a cancel's idempotency record names, for its payment. */
    static String endpoint(UUID paymentId) {
        return "POST /payments/" + paymentId + "/cancel";
    }

    /** A cancel request, from an authenticated merchant. */
    record Request(String merchantId, UUID paymentId, String idempotencyKey, byte[] requestHash) {}

    /** How T1 ended: with an answer already, or with the payment to cancel. */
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

    CancelPayment(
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
        if (start instanceof Start.Answered answered) {
            return answered.reply();
        }

        // The PSP call, keyed <attempt id>:cancel: a resend after a takeover reuses the key.
        Payments.Attempt attempt = payments.attempts(request.paymentId()).getLast();
        Optional<PspResult> result =
                attempt.state() == State.CANCELING
                        ? Optional.of(psps.cancelAch(attempt.psp(), attempt.id().toString()))
                        : Optional.empty();

        // T3: apply the PSP's answer and save the response built from the payment as it stands.
        return transactions.execute(
                status -> {
                    boolean tooLate = false;
                    if (result.isPresent()) {
                        switch (result.get()) {
                            case PspResult.Completed completed -> facts.apply(completed.fact());
                            case PspResult.Rejected rejected
                                    when PspGateway.TOO_LATE_TO_CANCEL.equals(rejected.reason()) -> {
                                tooLate = true;
                                backToProcessing(request.paymentId());
                            }
                            default ->
                                    log.warn(
                                            "Cancel of attempt {} answered {}; left canceling",
                                            attempt.id(),
                                            result.get());
                        }
                    }
                    Payments.Payment payment = payments.lock(request.paymentId());
                    Reply reply;
                    if (tooLate) {
                        reply = error(409, "payment_not_cancelable", PspGateway.TOO_LATE_TO_CANCEL, false);
                    } else {
                        int code = payment.state() == State.CANCELING ? 202 : 200;
                        reply = new Reply(code, view(payment));
                    }
                    IdempotencyRecords.Claim.Completed saved =
                            idempotency.complete(
                                    request.merchantId(), request.idempotencyKey(), reply.status(), reply.body());
                    return new Reply(saved.code(), saved.body());
                });
    }

    /**
     * The PSP can no longer cancel: the payment goes back to <i>processing</i>, unless a fact moved
     * it on while the cancel was in flight.
     */
    private void backToProcessing(UUID paymentId) {
        payments.lock(paymentId);
        Payments.Attempt current = payments.currentAttempt(paymentId);
        if (current.state() == State.CANCELING) {
            payments.transition(current, State.PROCESSING);
        }
    }

    /**
     * T1: claims the key and, under the payment's row lock, moves a <i>processing</i> ACH payment
     * to <i>canceling</i>, or answers.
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
            case IdempotencyRecords.Claim.TakenOver takenOver -> new Start.Resume();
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
                if (payment.method() != Method.ACH || payment.state() != State.PROCESSING) {
                    // A command the state machine rejects: saved, and nothing else changes.
                    Reply rejected =
                            error(409, "payment_not_cancelable", payment.state().wireName(), false);
                    IdempotencyRecords.Claim.Completed saved =
                            idempotency.complete(
                                    request.merchantId(),
                                    request.idempotencyKey(),
                                    rejected.status(),
                                    rejected.body());
                    yield new Start.Answered(new Reply(saved.code(), saved.body()));
                }
                payments.transition(payments.currentAttempt(payment.id()), State.CANCELING);
                idempotency.resource(
                        request.merchantId(), request.idempotencyKey(), payment.id().toString());
                yield new Start.Resume();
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
