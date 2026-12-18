package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * The risk deadline and the fallback policy (#99, ADRs 0010 and 0012): when the risk service gives
 * no decision within 100 ms, a card falls back to step up and an ACH payment is approved up to
 * $5,000 and rejected, retryably, above it. The fallback is committed as the attempt's risk outcome,
 * flagged, with its reason and the fallback policy's version, and a decision that arrives later is
 * not applied.
 *
 * <p>Its application context is its own, with the real 100 ms deadline (the shared one waits
 * longer, so tests can hold a request in its risk call), and a circuit breaker that never opens
 * here: {@link RiskCircuitBreakerTest} tests the breaker.
 */
@DirtiesContext
@TestPropertySource(
        properties = {
            "plumb.orchestrator.risk.deadline=100ms",
            "plumb.orchestrator.risk.circuit-breaker.failure-threshold=1000"
        })
class RiskFallbackTest extends OrchestratorTestBase {

    @Test
    void aCardWhoseRiskCallTimesOutIsAuthorizedWithStepUp() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> later(RiskDecision.APPROVE));

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(20_000, "card_ok"));

        JsonNode outcome = created.at("attempts").get(0).path("riskOutcome");
        assertThat(outcome.path("value").asString()).isEqualTo("step_up");
        assertThat(outcome.path("fallback").asBoolean()).isTrue();
        assertThat(outcome.path("reason").asString()).isEqualTo("RISK_TIMEOUT");
        assertThat(outcome.path("fallbackPolicy").asString()).isEqualTo("fallback-v1");
        // The PSP was asked to authenticate the payer: it waits for step-up, so nothing is
        // authorized yet. What follows a step-up comes with #100.
        assertThat(created.status()).as(created.text()).isEqualTo(202);
        assertThat(created.string("state")).isEqualTo("authorizing");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        assertThat(Simulators.PSP_A.admin().facts(attemptId)).isEmpty();
        assertThat(pspPayment(attemptId).string("payment", "state")).isEqualTo("awaiting_step_up");
    }

    @Test
    void anAchPaymentUpToTheCapWhoseRiskCallTimesOutIsSubmitted() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> later(RiskDecision.APPROVE));

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(500_000, "bank_ok"));

        assertThat(created.status()).as(created.text()).isEqualTo(201);
        assertThat(created.string("state")).isEqualTo("processing");
        JsonNode outcome = created.at("attempts").get(0).path("riskOutcome");
        assertThat(outcome.path("value").asString()).isEqualTo("approve");
        assertThat(outcome.path("fallback").asBoolean()).isTrue();
        assertThat(outcome.path("reason").asString()).isEqualTo("RISK_TIMEOUT");
        assertThat(outcome.path("fallbackPolicy").asString()).isEqualTo("fallback-v1");
    }

    /**
     * Over the cap the fallback rejects the attempt, retryably: it closes uncounted, the payment
     * stays in <i>created</i>, and nothing is saved under the key. Once risk answers again, a retry
     * with the same key opens a second attempt on the same payment, which goes through.
     */
    @Test
    void anAchPaymentOverTheCapIsRetryablyRejectedAndARetryWithTheSameKeyOpensASecondAttempt() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> later(RiskDecision.APPROVE));
        String key = UUID.randomUUID().toString();
        String body = achPayment(500_001, "bank_ok");

        Http.Response rejected = createPayment(merchant, key, body);

        assertThat(rejected.status()).as(rejected.text()).isEqualTo(503);
        assertThat(rejected.string("error")).isEqualTo("risk_unavailable");
        assertThat(rejected.headers().firstValue("Retry-After")).hasValue("1");
        String paymentId = rejected.string("paymentId");
        Http.Response waiting = getPayment(merchant, paymentId);
        assertThat(waiting.string("state")).isEqualTo("created");
        JsonNode first = waiting.at("attempts").get(0);
        assertThat(first.path("state").asString()).isEqualTo("declined");
        assertThat(first.path("counted").asBoolean()).isFalse();
        assertThat(first.path("uncountedReason").asString()).isEqualTo("RISK_UNAVAILABLE");
        assertThat(first.path("riskOutcome").path("value").asString()).isEqualTo("decline");
        assertThat(first.path("riskOutcome").path("fallback").asBoolean()).isTrue();
        assertThat(first.path("riskOutcome").path("reason").asString()).isEqualTo("RISK_TIMEOUT");
        String firstAttemptId = first.path("id").asString();
        assertThat(Simulators.PSP_A.admin().facts(firstAttemptId)).isEmpty();

        // Risk recovers; the client retries with the same key, at once: the lock was released.
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.APPROVE));
        Http.Response retried = createPayment(merchant, key, body);

        assertThat(retried.status()).as(retried.text()).isEqualTo(201);
        assertThat(retried.string("id")).isEqualTo(paymentId);
        assertThat(retried.string("state")).isEqualTo("processing");
        JsonNode attempts = retried.at("attempts");
        assertThat(attempts.size()).isEqualTo(2);
        assertThat(attempts.get(0).path("id").asString()).isEqualTo(firstAttemptId);
        assertThat(attempts.get(0).path("counted").asBoolean()).isFalse();
        JsonNode second = attempts.get(1);
        assertThat(second.path("number").asInt()).isEqualTo(2);
        assertThat(second.path("state").asString()).isEqualTo("processing");
        assertThat(second.path("counted").asBoolean()).isTrue();
        assertThat(second.path("riskOutcome").path("value").asString()).isEqualTo("approve");
        assertThat(second.path("riskOutcome").path("fallback").asBoolean()).isFalse();
        String secondAttemptId = second.path("id").asString();
        assertThat(risk.requests(merchant.id()))
                .extracting(r -> r.attemptId().toString())
                .containsExactly(firstAttemptId, secondAttemptId);
        assertThat(Simulators.PSP_A.admin().factTypes(secondAttemptId)).containsExactly("debit_processing");
        // The second attempt's response is the one saved.
        assertThat(createPayment(merchant, key, body).text()).isEqualTo(retried.text());
        assertThat(paymentEvents(paymentId))
                .extracting(e -> e.type() + ":" + e.payload().path("state").asString())
                .containsExactly(
                        "attempt.updated:created", "payment.updated:created",
                        "attempt.updated:declined",
                        "attempt.updated:created",
                        "attempt.updated:submitting", "payment.updated:submitting",
                        "attempt.updated:processing", "payment.updated:processing");
    }

    /** The fallback is the attempt's risk outcome for good: a decision that comes later isn't applied. */
    @Test
    void aDecisionThatArrivesAfterTheDeadlineIsNotApplied() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> later(RiskDecision.DECLINE));

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(10_000, "bank_ok"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        // The decline reaches the risk service's decision log, after the reply.
        await(() -> risk.decisions(merchant.id()), d -> !d.isEmpty(), "the late decision");
        assertThat(risk.decisions(merchant.id()))
                .extracting(d -> d.request().attemptId().toString() + ":" + d.decision())
                .containsExactly(attemptId + ":DECLINE");
        Http.Response payment = getPayment(merchant, paymentId);
        assertThat(payment.string("state")).isEqualTo("processing");
        JsonNode outcome = payment.at("attempts").get(0).path("riskOutcome");
        assertThat(outcome.path("value").asString()).isEqualTo("approve");
        assertThat(outcome.path("fallback").asBoolean()).isTrue();
        assertThat(paymentEvents(paymentId))
                .extracting(e -> e.payload().path("state").asString())
                .doesNotContain("declined");
    }

    @Test
    void anErrorOrAnUnreadableReplyFromRiskIsARiskErrorFallback() {
        Merchant merchant = newMerchant("new");
        risk.script(
                merchant.id(),
                request -> {
                    throw new IllegalStateException("risk service down");
                });
        Http.Response failed =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(10_000, "card_ok"));
        risk.script(merchant.id(), request -> Optional.empty());
        Http.Response unreadable =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(10_000, "card_ok"));

        for (Http.Response created : java.util.List.of(failed, unreadable)) {
            JsonNode outcome = created.at("attempts").get(0).path("riskOutcome");
            assertThat(outcome.path("value").asString()).as(created.text()).isEqualTo("step_up");
            assertThat(outcome.path("fallback").asBoolean()).isTrue();
            assertThat(outcome.path("reason").asString()).isEqualTo("RISK_ERROR");
        }
    }

    /** The risk stub answers {@code decision} after the 100 ms deadline. */
    static Optional<RiskDecision> later(RiskDecision decision) {
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return Optional.of(decision);
    }

    /** The attempt's payment as PSP A has it. */
    static Http.Response pspPayment(String attemptId) {
        return new Http(Simulators.PSP_A.url()).get("/v1/payments/" + attemptId);
    }
}
