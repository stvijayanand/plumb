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
 * <p>A request that takes over a key whose lock has run out resumes the payment from its state
 * (ADR 0007's crash recovery): in <i>created</i> it asks the risk service again with the same
 * attempt id; in <i>authorizing</i> or <i>submitting</i> it resends the authorize or the ACH submit
 * with the same PSP key; in any later state it builds the response from the payment and saves it.
 *
 * <p>An ACH payment whose bank account token's mandate the merchant has had revoked is rejected in
 * T1: a 422 {@code mandate_revoked}, saved like any business 4xx (ADR 0007), and no payment is
 * created.
 *
 * <p>A Postgres stall before the PSP call (a safety timeout, a lost connection) fails the request
 * with a retryable 503 that isn't saved, and releases the key's lock, best effort, so a replay
 * takes over at once (failure-mode rule 2).
 *
 * <p>So far the approved card and ACH paths: an approved card is authorized, an approved ACH
 * payment is submitted and answered once the PSP accepts the debit (<i>processing</i>). Other risk
 * outcomes and unknown outcomes come with their tickets; a PSP result other than an authorization
 * or an accepted debit leaves the payment in flight and saves a 202 that shows it, never a 201.
 */
@Component
class CreatePayment {

    static final String ENDPOINT = "POST /payments";

    private static final Logger log = LoggerFactory.getLogger(CreatePayment.class);

    /** The states a payment waits in for the PSP call's answer: the response is then a 202. */
    private static final Set<State> IN_FLIGHT = EnumSet.of(State.AUTHORIZING, State.SUBMITTING);

    /** A valid create request, from an authenticated merchant. */
    record Request(
            String merchantId,
            String idempotencyKey,
            byte[] requestHash,
            Method method,
            long amount,
            String pspToken,
            String invoiceReference) {}

    /**
     * How T1 ended: with an answer already, or with the key this request's, locked until {@code
     * lockedUntil}, and the payment it goes on with.
     */
    private sealed interface Start {

        record Answered(Reply reply) implements Start {}

        record Resume(UUID paymentId, OffsetDateTime lockedUntil) implements Start {}
    }

    /** The payment and its current attempt, as they stand before the PSP call. */
    private record BeforePsp(Payments.Payment payment, Payments.Attempt attempt) {}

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
    private final PspFacts facts;
    private final RevokedMandates mandates;
    private final RiskClient risk;
    private final PspGateway psps;
    private final OrchestratorProperties properties;
    private final JsonMapper json;

    CreatePayment(
            TransactionTemplate transactions,
            IdempotencyRecords idempotency,
            Payments payments,
            PspFacts facts,
            RevokedMandates mandates,
            RiskClient risk,
            PspGateway psps,
            OrchestratorProperties properties,
            JsonMapper json) {
        this.transactions = transactions;
        this.idempotency = idempotency;
        this.payments = payments;
        this.facts = facts;
        this.mandates = mandates;
        this.risk = risk;
        this.psps = psps;
        this.properties = properties;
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

        BeforePsp ready;
        try {
            ready = beforePsp(() -> decideRisk(paymentId));
        } catch (Stalled e) {
            log.warn("Postgres stalled before the PSP call for payment {}", paymentId, e);
            release(request, resume.lockedUntil());
            return unavailable();
        }
        Payments.Attempt attempt = ready.attempt();

        // The PSP call, keyed <attempt id>:authorize or <attempt id>:submit: a resend after a
        // takeover reuses the key.
        Optional<PspResult> result = pspCall(ready.payment(), attempt);

        // T3: apply the PSP's answer and save the response, built from the payment as it stands:
        // 201 once the PSP has authorized it (card) or accepted the debit (ACH), else 202 with the
        // payment still in flight. A webhook that
        // brought the same fact first has applied it already, and T3 ignores it (row 21). If a
        // request that took the key over saved first, its response is the one saved, and the one
        // answered.
        return transactions.execute(
                status -> {
                    result.ifPresent(
                            r -> {
                                switch (r) {
                                    case PspResult.Completed completed -> facts.apply(completed.fact());
                                    case PspResult.Pending pending -> facts.apply(pending.fact());
                                    default ->
                                            log.warn(
                                                    "PSP call for attempt {} answered {}; not handled yet",
                                                    attempt.id(),
                                                    r);
                                }
                            });
                    Payments.Payment payment = payments.lock(paymentId);
                    int code = IN_FLIGHT.contains(payment.state()) ? 202 : 201;
                    String body =
                            json.writeValueAsString(
                                    PaymentSnapshots.view(payment, payments.attempts(payment.id())));
                    IdempotencyRecords.Claim.Completed saved =
                            idempotency.complete(request.merchantId(), request.idempotencyKey(), code, body);
                    return new Reply(saved.code(), saved.body());
                });
    }

    /**
     * The PSP call the attempt's state asks for: a card authorize from <i>authorizing</i>, an ACH
     * submit from <i>submitting</i>, else none.
     */
    private Optional<PspResult> pspCall(Payments.Payment payment, Payments.Attempt attempt) {
        String attemptId = attempt.id().toString();
        return switch (attempt.state()) {
            case AUTHORIZING ->
                    Optional.of(
                            psps.authorize(
                                    attempt.psp(), attemptId, payment.amount(), payment.pspToken(), false));
            case SUBMITTING ->
                    Optional.of(psps.submitAch(attempt.psp(), attemptId, payment.amount(), payment.pspToken()));
            default -> Optional.empty();
        };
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
                        properties.pspFor(request.method()));
                idempotency.resource(
                        request.merchantId(), request.idempotencyKey(), paymentId.toString());
                yield new Start.Resume(paymentId, claimed.lockedUntil());
            }
            case IdempotencyRecords.Claim.TakenOver takenOver ->
                    new Start.Resume(UUID.fromString(takenOver.resourceId()), takenOver.lockedUntil());
        };
    }

    /**
     * The risk call and T2, if no risk outcome is committed yet: the payment and its current
     * attempt as they then stand. The risk call holds no transaction or lock, and a duplicate call for the same
     * attempt gets the decision the risk service already logged.
     */
    private BeforePsp decideRisk(UUID paymentId) {
        Payments.Payment payment = payments.payment(paymentId).orElseThrow();
        Payments.Attempt attempt = payments.attempts(paymentId).getLast();
        if (attempt.state() != State.CREATED) {
            return new BeforePsp(payment, attempt);
        }
        RiskDecision decision =
                risk.decide(
                                new RiskClient.RiskRequest(
                                        attempt.id(),
                                        paymentId,
                                        payment.merchantId(),
                                        payment.method(),
                                        payment.amount()))
                        .orElseThrow(
                                () -> new UnsupportedOperationException("the fallback policy comes later"));
        if (decision != RiskDecision.APPROVE) {
            throw new UnsupportedOperationException("risk decision " + decision + " comes later");
        }

        // T2: the risk outcome, which never changes after, and the new state. If another request
        // committed one meanwhile, that one stands.
        Payments.Attempt decided =
                transactions.execute(
                        status -> {
                            payments.lock(paymentId);
                            Payments.Attempt current = payments.attempt(attempt.id()).orElseThrow();
                            if (current.state() != State.CREATED) {
                                return current;
                            }
                            payments.commitRiskOutcome(
                                    current, new Payments.RiskOutcome(decision, false, null, null));
                            payments.transition(
                                    current,
                                    payment.method() == Method.ACH ? State.SUBMITTING : State.AUTHORIZING);
                            return payments.attempt(attempt.id()).orElseThrow();
                        });
        return new BeforePsp(payment, decided);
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
        try {
            transactions.executeWithoutResult(
                    status ->
                            idempotency.release(
                                    request.merchantId(), request.idempotencyKey(), lockedUntil));
        } catch (RuntimeException e) {
            log.warn(
                    "Could not release key {} of {}; its lock runs out by itself",
                    request.idempotencyKey(),
                    request.merchantId(),
                    e);
        }
    }

    private Reply unavailable() {
        return new Reply(503, json.writeValueAsString(ApiError.SERVICE_UNAVAILABLE), true);
    }

    private Reply error(int status, String error, String paymentId, boolean retryable) {
        return new Reply(status, json.writeValueAsString(new ApiError(error, null, paymentId)), retryable);
    }
}
