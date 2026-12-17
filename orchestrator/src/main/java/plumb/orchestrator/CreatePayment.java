package plumb.orchestrator;

import java.time.OffsetDateTime;
import java.util.Optional;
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
 * attempt id; in <i>authorizing</i> it resends the authorize with the same PSP key; in any later
 * state it builds the response from the payment and saves it.
 *
 * <p>A Postgres stall before the PSP call (a safety timeout, a lost connection) fails the request
 * with a retryable 503 that isn't saved, and releases the key's lock, best effort, so a replay
 * takes over at once (failure-mode rule 2).
 *
 * <p>So far the approved card path. Other risk outcomes, ACH and unknown outcomes come with their
 * tickets; a PSP result other than an authorization leaves the payment in <i>authorizing</i> and
 * saves a 202 that shows it, never a 201.
 */
@Component
class CreatePayment {

    static final String ENDPOINT = "POST /payments";

    private static final Logger log = LoggerFactory.getLogger(CreatePayment.class);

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
     * The answer: status and JSON body; a retryable one tells the client to retry after a second.
     */
    record Reply(int status, String body, boolean retryable) {

        Reply(int status, String body) {
            this(status, body, false);
        }
    }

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
    private final RiskClient risk;
    private final PspGateway psps;
    private final OrchestratorProperties properties;
    private final JsonMapper json;

    CreatePayment(
            TransactionTemplate transactions,
            IdempotencyRecords idempotency,
            Payments payments,
            PspFacts facts,
            RiskClient risk,
            PspGateway psps,
            OrchestratorProperties properties,
            JsonMapper json) {
        this.transactions = transactions;
        this.idempotency = idempotency;
        this.payments = payments;
        this.facts = facts;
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

        // The PSP call, keyed <attempt id>:authorize: a resend after a takeover reuses the key.
        Optional<PspResult> result =
                attempt.state() == State.AUTHORIZING
                        ? Optional.of(
                                psps.authorize(
                                        attempt.psp(),
                                        attempt.id().toString(),
                                        ready.payment().amount(),
                                        ready.payment().pspToken(),
                                        false))
                        : Optional.empty();

        // T3: apply the PSP's answer and save the response, built from the payment as it stands:
        // 201 once it is authorized, else 202 with the payment still in flight. If a request that
        // took the key over saved first, its response is the one saved, and the one answered.
        return transactions.execute(
                status -> {
                    result.ifPresent(
                            r -> {
                                switch (r) {
                                    case PspResult.Completed completed -> facts.apply(completed.fact());
                                    default ->
                                            log.warn(
                                                    "Authorize of attempt {} answered {}; not handled yet",
                                                    attempt.id(),
                                                    r);
                                }
                            });
                    Payments.Payment payment = payments.lock(paymentId);
                    int code = payment.state() == State.AUTHORIZING ? 202 : 201;
                    String body =
                            json.writeValueAsString(
                                    PaymentSnapshots.view(payment, payments.attempts(payment.id())));
                    IdempotencyRecords.Claim.Completed saved =
                            idempotency.complete(request.merchantId(), request.idempotencyKey(), code, body);
                    return new Reply(saved.code(), saved.body());
                });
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
                            payments.transition(current, State.AUTHORIZING);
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
