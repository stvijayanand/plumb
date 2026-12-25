package plumb.orchestrator;

import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Creating a payment, step by step (design doc section 3): T1 claims the idempotency key and
 * inserts the payment in <i>created</i>; the risk call holds no transaction or lock; T2 commits the
 * attempt's risk outcome and the new state; the PSP call; T3 applies the PSP result through the
 * apply-PSP-fact function and saves the response.
 *
 * <p>A request that takes over a key whose lock has run out resumes the payment from its state (ADR
 * 0007's crash recovery): in <i>created</i> it asks the risk service again with the same attempt
 * id; in <i>authorizing</i> or <i>submitting</i>, or their unknown-outcome twin, it resends the
 * authorize or the ACH submit with the same PSP key; in any later state it builds the response from
 * the payment and saves it.
 *
 * <p>An ACH payment whose bank account token's mandate the merchant has had revoked is rejected in
 * T1: a 422 {@code mandate_revoked}, saved like any business 4xx (ADR 0007), and no payment is
 * created.
 *
 * <p>A Postgres stall before the PSP call (a safety timeout, a lost connection) fails the request
 * with a retryable 503 that isn't saved, and releases the key's lock, best effort, so a replay
 * takes over at once (failure-mode rule 2). One in T3 is retried in the request first, and only
 * then answered the same way, leaving the payment in flight for the replay or the {@link Sweeper}
 * ({@link RequestCommits}).
 *
 * <p>The risk outcome is the risk service's decision within the deadline, or the fallback ({@link
 * RiskCheck}). Approve authorizes a card or submits an ACH debit; step up authorizes a card with
 * payer authentication; decline ends the payment <i>declined</i> with no PSP call and saves a 402
 * {@code risk_declined}. A fallback that declines (an ACH payment over the cap) ends the attempt
 * {@code RISK_UNAVAILABLE}: it closes uncounted, the payment stays in <i>created</i>, and the reply
 * is a retryable 503 {@code risk_unavailable} that isn't saved, with the key's lock released; a
 * retry with the same key opens the next attempt on the same payment. So does an attempt that would
 * go on to a PSP call when every PSP for its method has its circuit open: it ends {@code
 * PSP_UNAVAILABLE} before any PSP call, and the reply is a retryable 503 {@code psp_unavailable}
 * (#138). Review authorizes a card
 * and holds it <i>in review</i> once authorized; an ACH payment in review, or with a step-up
 * outcome, which ACH treats as review, waits <i>in review</i> with no PSP call. An analyst's
 * decision moves either on ({@link DecideReview}).
 *
 * <p>A step-up authorize the PSP answers with payer authentication to do moves the payment to
 * <i>awaiting step up</i>, and saves a 202. A PSP call with no answer that says what happened (a
 * timeout, a reset, a 5xx) commits <i>authorization unknown</i> or <i>submit unknown</i> and saves
 * a 202 that shows it, with no status query in the request (#101); a PSP fact or the sweeper
 * resolves it. A {@code NotExecutedRetry} is resent with the same key within the PSP timeout, and
 * past it leaves the payment in flight ({@link PspCalls}). A PSP decline (#103) saves a 202 with
 * the payment <i>retry scheduled</i> if it was soft and the payment has counted attempts left, and
 * otherwise a 402 {@code payment_failed}; so does an ACH debit whose mandate was revoked after T1,
 * which fails in T2 with no PSP call. Any other PSP result than an authorization or an accepted
 * debit leaves the payment in flight and saves a 202 that shows it, never a 201.
 */
@Component
class CreatePayment {

    static final String ENDPOINT = "POST /payments";

    private static final Logger log = LoggerFactory.getLogger(CreatePayment.class);

    /**
     * The states a payment waits in for the PSP call's answer, or for its next attempt: the
     * response is then a 202.
     */
    private static final Set<State> IN_FLIGHT =
            EnumSet.of(
                    State.AUTHORIZING,
                    State.AUTHORIZATION_UNKNOWN,
                    State.AWAITING_STEP_UP,
                    State.SUBMITTING,
                    State.SUBMIT_UNKNOWN,
                    State.RETRY_SCHEDULED);

    /** A valid create request, from an authenticated merchant. */
    record Request(
            String merchantId,
            String idempotencyKey,
            byte[] requestHash,
            Method method,
            long amount,
            String pspToken,
            String invoiceReference,
            PayerContext.Payer payer,
            PayerContext.PaymentMethod paymentMethod) {}

    /**
     * How T1 ended: with an answer already, or with the key this request's, locked until {@code
     * lockedUntil}, and the payment it goes on with.
     */
    private sealed interface Start {

        record Answered(Reply reply) implements Start {}

        record Resume(UUID paymentId, OffsetDateTime lockedUntil) implements Start {}
    }

    /** A Postgres stall before the PSP call. */
    private static final class Stalled extends RuntimeException {

        private static final long serialVersionUID = 1L;

        Stalled(RuntimeException cause) {
            super(cause);
        }
    }

    private final TransactionTemplate transactions;
    private final IdempotencyRecords idempotency;
    private final Payments payments;
    private final PspCalls pspCalls;
    private final RequestCommits requestCommits;
    private final RevokedMandates mandates;
    private final AttemptRisk attemptRisk;
    private final JsonMapper json;

    CreatePayment(
            TransactionTemplate transactions,
            IdempotencyRecords idempotency,
            Payments payments,
            PspCalls pspCalls,
            RequestCommits requestCommits,
            RevokedMandates mandates,
            AttemptRisk attemptRisk,
            JsonMapper json) {
        this.transactions = transactions;
        this.idempotency = idempotency;
        this.payments = payments;
        this.pspCalls = pspCalls;
        this.requestCommits = requestCommits;
        this.mandates = mandates;
        this.attemptRisk = attemptRisk;
        this.json = json;
    }

    Reply create(Request request) {
        Start start;
        try {
            start = beforePsp(() -> transactions.execute(status -> begin(request, status)));
        } catch (Stalled e) {
            // T1 rolled back: no lock was taken.
            log.warn("Postgres stalled claiming key {} of {}", request.idempotencyKey(), request.merchantId(), e);
            return unavailable();
        }
        Start.Resume resume;
        switch (start) {
            case Start.Answered answered -> {
                return answered.reply();
            }
            case Start.Resume r -> resume = r;
        }
        UUID paymentId = resume.paymentId();

        AttemptRisk.BeforePsp ready;
        try {
            ready = beforePsp(() -> attemptRisk.decide(paymentId));
        } catch (Stalled e) {
            log.warn("Postgres stalled before the PSP call for payment {}", paymentId, e);
            release(request, resume.lockedUntil());
            return unavailable();
        }
        Payments.Attempt attempt = ready.attempt();
        Optional<String> unavailable = attempt.uncountedReason().map(CreatePayment::unavailableError);
        if (unavailable.isPresent() && payments.payment(paymentId).orElseThrow().state() == State.CREATED) {
            // A retryable 503 that isn't saved, and the lock released, so a retry with the same
            // key opens the next attempt on the same payment at once.
            release(request, resume.lockedUntil());
            return error(503, unavailable.get(), paymentId.toString(), true);
        }

        // The PSP call, keyed <attempt id>:authorize or <attempt id>:submit: a resend after a
        // takeover reuses the key.
        Optional<PspResult> result = pspCalls.send(ready.payment(), attempt);

        // T3: apply the PSP's answer and save the response, built from the payment as it stands:
        // 201 once the PSP has authorized it (card) or accepted the debit (ACH), else 202 with the
        // payment still in flight. A webhook that
        // brought the same fact first has applied it already, and T3 ignores it (row 21). If a
        // request that took the key over saved first, its response is the one saved, and the one
        // answered.
        // A Postgres stall here is retried, then left to a replay or the sweeper (row 22).
        Optional<Reply> answered = requestCommits.afterPsp(
                status -> {
                    result.ifPresent(r -> pspCalls.apply(attempt, r));
                    Payments.Payment payment = payments.lock(paymentId);
                    Reply reply = response(payment);
                    IdempotencyRecords.Claim.Completed saved =
                            idempotency.complete(
                                    request.merchantId(),
                                    request.idempotencyKey(),
                                    reply.status(),
                                    reply.body());
                    return new Reply(saved.code(), saved.body());
                });
        if (answered.isEmpty()) {
            release(request, resume.lockedUntil());
            return unavailable();
        }
        return answered.get();
    }

    /** The retryable error an attempt closed uncounted for {@code reason} answers. */
    private static String unavailableError(String reason) {
        return switch (reason) {
            case Payments.RISK_UNAVAILABLE -> "risk_unavailable";
            case Payments.PSP_UNAVAILABLE -> "psp_unavailable";
            default -> throw new IllegalStateException("Unknown uncounted reason " + reason);
        };
    }

    /**
     * The response saved for the payment as it stands: a 402 {@code risk_declined} with the
     * payment's id once risk declined it, and never why (ADR 0011); a 402 {@code payment_failed}
     * with its id once it failed (a hard decline, a mandate revoked since); a 409 {@code
     * payment_canceled} with its id for a replay of a payment the sweeper canceled, abandoned in
     * <i>created</i>; a 202 while it waits in flight for the PSP or for a scheduled retry; else a
     * 201.
     */
    private Reply response(Payments.Payment payment) {
        if (payment.state() == State.DECLINED) {
            return error(402, "risk_declined", payment.id().toString(), false);
        }
        if (payment.state() == State.FAILED) {
            return error(402, "payment_failed", payment.id().toString(), false);
        }
        if (payment.state() == State.CANCELED) {
            return error(409, "payment_canceled", payment.id().toString(), false);
        }
        int code = IN_FLIGHT.contains(payment.state()) ? 202 : 201;
        return new Reply(
                code,
                json.writeValueAsString(payments.view(payment)));
    }

    /** T1: claims the key and inserts the payment in <i>created</i>, or answers. */
    private Start begin(Request request, TransactionStatus status) {
        IdempotencyRecords.Claim claim =
                idempotency.claim(
                        request.merchantId(), request.idempotencyKey(), ENDPOINT, request.requestHash());
        return switch (claim) {
            case IdempotencyRecords.Claim.Completed saved ->
                    new Start.Answered(new Reply(saved.code(), saved.body()));
            case IdempotencyRecords.Claim.InProgress inProgress ->
                    new Start.Answered(error(409, "request_in_progress", null, true));
            case IdempotencyRecords.Claim.Reused reused ->
                    new Start.Answered(error(422, "idempotency_key_reused", null, false));
            case IdempotencyRecords.Claim.Claimed claimed -> {
                Optional<UUID> existing =
                        payments.paymentIdByKey(request.merchantId(), request.idempotencyKey());
                if (existing.isPresent()) {
                    // The key's record was purged, but the payment keeps its key for good: save
                    // nothing and create nothing.
                    status.setRollbackOnly();
                    yield new Start.Answered(
                            error(409, "idempotency_key_expired", existing.get().toString(), false));
                }
                if (request.method() == Method.ACH
                        && mandates.isRevoked(request.merchantId(), request.pspToken())) {
                    // A command the state machine rejects: saved, and no payment is created.
                    Reply rejected = error(422, "mandate_revoked", null, false);
                    IdempotencyRecords.Claim.Completed saved =
                            idempotency.complete(
                                    request.merchantId(),
                                    request.idempotencyKey(),
                                    rejected.status(),
                                    rejected.body());
                    yield new Start.Answered(new Reply(saved.code(), saved.body()));
                }
                UUID paymentId = UUID.randomUUID();
                payments.create(
                        paymentId,
                        request.merchantId(),
                        request.idempotencyKey(),
                        request.method(),
                        request.amount(),
                        request.pspToken(),
                        request.invoiceReference(),
                        request.payer(),
                        request.paymentMethod());
                idempotency.resource(
                        request.merchantId(), request.idempotencyKey(), paymentId.toString());
                yield new Start.Resume(paymentId, claimed.lockedUntil());
            }
            case IdempotencyRecords.Claim.TakenOver takenOver ->
                    new Start.Resume(UUID.fromString(takenOver.resourceId()), takenOver.lockedUntil());
        };
    }

    /** Runs a step before the PSP call, turning a Postgres stall into {@link Stalled}. */
    private static <T> T beforePsp(Supplier<T> step) {
        try {
            return step.get();
        } catch (RuntimeException e) {
            if (DatabaseStalls.isStall(e)) {
                throw new Stalled(e);
            }
            throw e;
        }
    }

    /** Releases this request's lock on its key so a replay takes over at once; best effort. */
    private void release(Request request, OffsetDateTime lockedUntil) {
        requestCommits.release(request.merchantId(), request.idempotencyKey(), lockedUntil);
    }

    private Reply unavailable() {
        return new Reply(503, json.writeValueAsString(ApiError.SERVICE_UNAVAILABLE), true);
    }

    private Reply error(int status, String error, String paymentId, boolean retryable) {
        return new Reply(status, json.writeValueAsString(new ApiError(error, null, paymentId)), retryable);
    }
}
