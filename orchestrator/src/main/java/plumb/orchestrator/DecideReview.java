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
 * An analyst's decision on a payment <i>in review</i> (#100), through the admin API. T1 claims the
 * idempotency key, locks the payment's row and applies the decision:
 *
 * <ul>
 *   <li>a card, approved: <i>authorized</i>, and the capture worker captures it. No PSP call.
 *   <li>a card, declined: <i>voiding</i>, then the PSP void, keyed {@code <attempt id>:void}.
 *   <li>an ACH payment, approved: routed to its PSP (#136), <i>submitting</i>, then the PSP submit,
 *       keyed {@code <attempt id>:submit}; or <i>failed</i>, with no PSP call and no PSP, if the
 *       merchant's mandate for its token was revoked while it waited (#103). With every PSP for
 *       ACH down (its circuit open) the decision is not applied: a retryable 503 {@code
 *       psp_unavailable} that saves nothing, and the payment stays <i>in review</i> (#138).
 *   <li>an ACH payment, declined: <i>canceled</i>. Nothing reached the PSP, so no PSP call.
 * </ul>
 *
 * <p>T3 applies the PSP's answer through the apply-PSP-fact function and saves the response: 200
 * with the payment, or 202 while it waits in <i>voiding</i> or <i>submitting</i>, or in their
 * unknown-outcome twin if the PSP gave no answer that says what happened (#101), which a PSP fact
 * or the {@link Sweeper} resolves. There is no review SLA timer (Phase 4).
 *
 * <p>A decision on a payment not in review is a command the state machine rejects: a 409 {@code
 * payment_not_in_review} naming the state, saved like any business 4xx (ADR 0007), and nothing else
 * changes. The admin API has no merchant, so a decision's key is the payment's merchant's: unique
 * per merchant like every key, under an endpoint of its own.
 *
 * <p>A request that takes over a key whose lock has run out resumes from the payment's state: in
 * <i>voiding</i>, <i>submitting</i> or either's unknown-outcome twin it resends with the same PSP
 * key; in any other state it builds the response from the payment and saves it. A Postgres stall in
 * T1 rolls it back and fails the request with a retryable 503 that saves nothing; so does one in
 * the lookup before it.
 */
@Component
class DecideReview {

    private static final Logger log = LoggerFactory.getLogger(DecideReview.class);

    /** The states a decision waits in for the PSP: the response is then a 202. */
    private static final Set<State> IN_FLIGHT =
            EnumSet.of(State.VOIDING, State.VOID_UNKNOWN, State.SUBMITTING, State.SUBMIT_UNKNOWN);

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

        /** The request goes on with the key, locked until {@code lockedUntil}. */
        record Resume(OffsetDateTime lockedUntil) implements Start {}
    }

    private final TransactionTemplate transactions;
    private final IdempotencyRecords idempotency;
    private final Payments payments;
    private final PspCalls pspCalls;
    private final RequestCommits requestCommits;
    private final RevokedMandates mandates;
    private final PspRouter router;
    private final JsonMapper json;

    DecideReview(
            TransactionTemplate transactions,
            IdempotencyRecords idempotency,
            Payments payments,
            PspCalls pspCalls,
            RequestCommits requestCommits,
            RevokedMandates mandates,
            PspRouter router,
            JsonMapper json) {
        this.transactions = transactions;
        this.idempotency = idempotency;
        this.payments = payments;
        this.pspCalls = pspCalls;
        this.requestCommits = requestCommits;
        this.mandates = mandates;
        this.router = router;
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
        Start.Resume resume;
        switch (start) {
            case Start.Answered answered -> {
                return answered.reply();
            }
            case Start.Resume r -> resume = r;
        }

        // The PSP call the decision asks for: a resend after a takeover reuses the key.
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
                            return save(merchantId.get(), request, payment);
                        });
        if (answered.isEmpty()) {
            requestCommits.release(merchantId.get(), request.idempotencyKey(), resume.lockedUntil());
            return new Reply(503, json.writeValueAsString(ApiError.SERVICE_UNAVAILABLE), true);
        }
        return answered.get();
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
            case IdempotencyRecords.Claim.TakenOver takenOver -> new Start.Resume(takenOver.lockedUntil());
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
                if (next == State.SUBMITTING && mandates.blockSubmit(payment)) {
                    // Revoked while it waited in review: no debit is submitted on it.
                    next = State.FAILED;
                }
                Payments.Attempt attempt = payments.currentAttempt(payment.id());
                if (next == State.SUBMITTING) {
                    Optional<String> psp = router.route(payment.method());
                    if (psp.isEmpty()) {
                        // Every PSP for ACH has its circuit open: the decision isn't applied, and
                        // nothing is saved, so the analyst can send it again with the same key.
                        status.setRollbackOnly();
                        yield new Start.Answered(error(503, "psp_unavailable", payment.id().toString(), true));
                    }
                    payments.route(attempt, psp.get());
                }
                payments.transition(attempt, next);
                idempotency.resource(merchantId, request.idempotencyKey(), payment.id().toString());
                if (next == State.AUTHORIZED || next == State.CANCELED || next == State.FAILED) {
                    // No PSP call: the decision is done.
                    yield new Start.Answered(save(merchantId, request, payments.lock(payment.id())));
                }
                yield new Start.Resume(claimed.lockedUntil());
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
     * Saves the response for the payment as it stands: 202 while it waits for the PSP, else 200.
     */
    private Reply save(String merchantId, Request request, Payments.Payment payment) {
        int code = IN_FLIGHT.contains(payment.state()) ? 202 : 200;
        String body =
                json.writeValueAsString(payments.view(payment));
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
