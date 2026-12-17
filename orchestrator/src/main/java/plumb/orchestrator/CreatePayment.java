package plumb.orchestrator;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Creating a payment, step by step (design doc section 3): T1 claims the idempotency key and
 * inserts the payment in <i>created</i>; the risk call holds no transaction or lock; T2 commits the
 * attempt's risk outcome and the new state; the PSP call; T3 applies the PSP result through the
 * apply-PSP-fact function and saves the response.
 *
 * <p>So far the approved card path. Other risk outcomes, ACH, unknown outcomes and the rest of ADR
 * 0007 come with their tickets; a PSP result other than an authorization leaves the payment in
 * <i>authorizing</i> and saves a 202 that shows it, never a 201.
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

    /** The answer: status and JSON body. */
    record Reply(int status, String body) {}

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
        // T1: claim the key and insert the payment in created.
        record Started(IdempotencyRecords.Claim claim, Payments.Attempt attempt) {}
        Started started =
                transactions.execute(
                        status -> {
                            IdempotencyRecords.Claim claim =
                                    idempotency.claim(
                                            request.merchantId(),
                                            request.idempotencyKey(),
                                            ENDPOINT,
                                            request.requestHash());
                            if (!(claim instanceof IdempotencyRecords.Claim.Claimed)) {
                                return new Started(claim, null);
                            }
                            UUID paymentId = UUID.randomUUID();
                            Payments.Attempt attempt =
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
                            return new Started(claim, attempt);
                        });
        switch (started.claim()) {
            case IdempotencyRecords.Claim.Completed saved -> {
                return new Reply(saved.code(), saved.body());
            }
            case IdempotencyRecords.Claim.InProgress inProgress -> {
                return error(409, "request_in_progress");
            }
            case IdempotencyRecords.Claim.Reused reused -> {
                return error(422, "idempotency_key_reused");
            }
            case IdempotencyRecords.Claim.Claimed claimed -> {
                // Carry on below.
            }
        }
        Payments.Attempt attempt = started.attempt();

        // The risk call: no transaction, no lock.
        RiskDecision decision =
                risk.decide(
                                new RiskClient.RiskRequest(
                                        attempt.id(),
                                        attempt.paymentId(),
                                        request.merchantId(),
                                        request.method(),
                                        request.amount()))
                        .orElseThrow(
                                () -> new UnsupportedOperationException("the fallback policy comes later"));
        if (decision != RiskDecision.APPROVE) {
            throw new UnsupportedOperationException("risk decision " + decision + " comes later");
        }

        // T2: the risk outcome, which never changes after, and the new state.
        Payments.Attempt authorizing =
                transactions.execute(
                        status -> {
                            payments.lock(attempt.paymentId());
                            payments.commitRiskOutcome(
                                    attempt, new Payments.RiskOutcome(decision, false, null, null));
                            payments.transition(attempt, State.AUTHORIZING);
                            return payments.attempt(attempt.id()).orElseThrow();
                        });

        // The PSP call, keyed <attempt id>:authorize.
        PspResult result =
                psps.authorize(
                        authorizing.psp(),
                        authorizing.id().toString(),
                        request.amount(),
                        request.pspToken(),
                        false);

        // T3: apply the PSP's answer and save the response, built from the payment as it stands:
        // 201 once it is authorized, else 202 with the payment still in flight.
        return transactions.execute(
                status -> {
                    switch (result) {
                        case PspResult.Completed completed -> facts.apply(completed.fact());
                        default ->
                                log.warn(
                                        "Authorize of attempt {} answered {}; not handled yet",
                                        authorizing.id(),
                                        result);
                    }
                    Payments.Payment payment = payments.lock(authorizing.paymentId());
                    int code = payment.state() == State.AUTHORIZING ? 202 : 201;
                    String body =
                            json.writeValueAsString(
                                    PaymentSnapshots.view(payment, payments.attempts(payment.id())));
                    idempotency.complete(request.merchantId(), request.idempotencyKey(), code, body);
                    return new Reply(code, body);
                });
    }

    private Reply error(int status, String error) {
        return new Reply(status, json.writeValueAsString(new ApiError(error, null, null)));
    }
}
