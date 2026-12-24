package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * No PSP healthy for the payment's method (#138, design doc section 11, row 18, failure-mode rule
 * 5): with every eligible circuit open, the attempt ends in T2, before any PSP call, as {@code
 * PSP_UNAVAILABLE}: <i>declined</i>, uncounted, with no PSP, and the payment stays in
 * <i>created</i>. A create answers a retryable 503 {@code psp_unavailable} that isn't saved; an
 * automatic retry is scheduled again. An analyst's approval of an ACH payment in review, which
 * would route it, is answered the same way and not applied.
 *
 * <p>Its application context is its own: each PSP's circuit opens on one call with no answer that
 * says what happened and stays open a minute, longer than any test here, so only a call's success
 * closes it. Both PSPs go down on the orchestrator's side of the network: every call answers at once
 * with no answer that says what happened. The lock is 2 s so the sweeper soon takes up the payments
 * left unknown, and once the PSPs are back its successful calls close their circuits.
 */
@DirtiesContext
@TestPropertySource(
        properties = {
            "plumb.orchestrator.psps.psp-a.circuit-breaker.failure-threshold=1",
            "plumb.orchestrator.psps.psp-a.circuit-breaker.open-for=1m",
            "plumb.orchestrator.psps.psp-b.circuit-breaker.failure-threshold=1",
            "plumb.orchestrator.psps.psp-b.circuit-breaker.open-for=1m",
            "plumb.orchestrator.psp-timeout=500ms",
            "plumb.orchestrator.idempotency.lock-duration=2s",
            "plumb.orchestrator.sweeper.interval=100ms"
        })
class PspUnavailableTest extends OrchestratorTestBase {

    /** Payments left unknown at a PSP to take it down, which the sweeper resolves once it is back. */
    private final List<Runnable> unknown = new ArrayList<>();

    /** Both PSPs back: the sweeper resolves the payments left unknown, and both circuits close. */
    @AfterEach
    void bringBothPspsBack() {
        pspCalls.clearFaults();
        awaitBothCircuitsClosed();
        unknown.forEach(Runnable::run);
        unknown.clear();
    }

    /**
     * Both PSPs down: the create answers 503 {@code psp_unavailable} with the payment id, and the
     * attempt closes uncounted with no PSP. Nothing is saved and the lock is released, so a retry with
     * the same key at once opens another attempt, which ends the same way. Once a PSP is back, a
     * retry with the same key succeeds on the same payment, with a new attempt.
     */
    @Test
    void withBothPspsDownACreateIsRetryablyRejectedAndARetryAfterRecoverySucceedsOnTheSamePayment() {
        Merchant merchant = newMerchant("new");
        takeBothPspsDown(merchant);
        String key = UUID.randomUUID().toString();
        String body = cardPayment(46_000, "card_ok");

        Http.Response rejected = createPayment(merchant, key, body);

        assertThat(rejected.status()).as(rejected.text()).isEqualTo(503);
        assertThat(rejected.string("error")).isEqualTo("psp_unavailable");
        assertThat(rejected.headers().firstValue("Retry-After")).hasValue("1");
        String paymentId = rejected.string("paymentId");
        Http.Response waiting = getPayment(merchant, paymentId);
        assertThat(waiting.string("state")).isEqualTo("created");
        JsonNode first = waiting.at("attempts").get(0);
        assertThat(first.path("state").asString()).isEqualTo("declined");
        assertThat(first.path("counted").asBoolean()).isFalse();
        assertThat(first.path("uncountedReason").asString()).isEqualTo("PSP_UNAVAILABLE");
        assertThat(first.path("psp").isNull()).isTrue();
        assertThat(first.path("riskOutcome").path("value").asString()).isEqualTo("approve");
        String firstAttemptId = first.path("id").asString();
        assertThat(pspCalls.calls(firstAttemptId)).isEmpty();

        // Not saved, and the lock released: the same key goes on at once, with a second attempt.
        Http.Response again = createPayment(merchant, key, body);
        assertThat(again.status()).as(again.text()).isEqualTo(503);
        assertThat(again.string("paymentId")).isEqualTo(paymentId);
        assertThat(getPayment(merchant, paymentId).at("attempts"))
                .extracting(a -> a.path("uncountedReason").asString())
                .containsExactly("PSP_UNAVAILABLE", "PSP_UNAVAILABLE");

        pspCalls.clearFaults();
        awaitBothCircuitsClosed();
        Http.Response retried = createPayment(merchant, key, body);

        assertThat(retried.status()).as(retried.text()).isEqualTo(201);
        assertThat(retried.string("id")).isEqualTo(paymentId);
        JsonNode attempts = retried.at("attempts");
        assertThat(attempts.size()).isEqualTo(3);
        JsonNode third = attempts.get(2);
        assertThat(third.path("number").asInt()).isEqualTo(3);
        assertThat(third.path("counted").asBoolean()).isTrue();
        assertThat(third.path("psp").asString()).isEqualTo("psp-a");
        assertThat(pspCalls.calls(third.path("id").asString()))
                .extracting(PspCallLog.Call::operation)
                .startsWith("authorize");
        // The third attempt's response is the one saved.
        assertThat(createPayment(merchant, key, body).text()).isEqualTo(retried.text());
        unknown.add(() -> awaitState(merchant, paymentId, "captured"));
    }

    /**
     * An automatic retry falling due with both PSPs down, for a soft-declined card and an R01 ACH
     * debit: the new attempt ends {@code PSP_UNAVAILABLE} with no PSP call, doesn't count, and the
     * retry is scheduled again rather than leaving the payment in <i>created</i>.
     */
    @Test
    void anAutomaticRetryWithBothPspsDownIsScheduledAgainAndNotCounted() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        Http.Response ach =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(47_000, "bank_debit_failed_r01"));
        assertThat(ach.string("state")).as(ach.text()).isEqualTo("processing");
        advanceClock("P1D");
        // Tuesday: the debit failed R01, and is reinitiated on Thursday.
        assertThat(getPayment(merchant, ach.string("id")).string("state")).isEqualTo("retry_scheduled");
        Http.Response card =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(48_000, "card_soft_decline"));
        // Retried on Wednesday.
        assertThat(card.string("state")).as(card.text()).isEqualTo("retry_scheduled");
        takeBothPspsDown(merchant);

        advanceClock("P2D");

        for (Http.Response payment : List.of(ach, card)) {
            Http.Response rescheduled = getPayment(merchant, payment.string("id"));
            assertThat(rescheduled.string("state")).as(rescheduled.text()).isEqualTo("retry_scheduled");
            JsonNode attempts = rescheduled.at("attempts");
            assertThat(attempts.size()).as(rescheduled.text()).isGreaterThan(1);
            assertThat(attempts.get(0).path("counted").asBoolean()).isTrue();
            for (int i = 1; i < attempts.size(); i++) {
                JsonNode retry = attempts.get(i);
                assertThat(retry.path("state").asString()).isEqualTo("declined");
                assertThat(retry.path("counted").asBoolean()).isFalse();
                assertThat(retry.path("uncountedReason").asString()).isEqualTo("PSP_UNAVAILABLE");
                assertThat(retry.path("psp").isNull()).isTrue();
                assertThat(pspCalls.calls(retry.path("id").asString())).isEmpty();
            }
        }
    }

    /**
     * An analyst approves an ACH payment in review while both PSPs are down: the decision isn't
     * applied, a retryable 503 {@code psp_unavailable} that saves nothing, and the payment stays in
     * review. Once a PSP is back, the same decision with the same key submits it.
     */
    @Test
    void approvingAnAchPaymentInReviewWithBothPspsDownIsRetryablyRejected() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));
        Http.Response inReview = createPayment(merchant, UUID.randomUUID().toString(), achPayment(49_000, "bank_ok"));
        assertThat(inReview.string("state")).as(inReview.text()).isEqualTo("in_review");
        String paymentId = inReview.string("id");
        takeBothPspsDown(newMerchant("new"));
        String key = UUID.randomUUID().toString();

        Http.Response rejected = decide(paymentId, key, "approve");

        assertThat(rejected.status()).as(rejected.text()).isEqualTo(503);
        assertThat(rejected.string("error")).isEqualTo("psp_unavailable");
        assertThat(rejected.headers().firstValue("Retry-After")).hasValue("1");
        Http.Response waiting = getPayment(merchant, paymentId);
        assertThat(waiting.string("state")).isEqualTo("in_review");
        JsonNode attempt = waiting.at("attempts").get(0);
        assertThat(attempt.path("psp").isNull()).isTrue();
        assertThat(pspCalls.calls(attempt.path("id").asString())).isEmpty();

        pspCalls.clearFaults();
        awaitBothCircuitsClosed();
        Http.Response approved = decide(paymentId, key, "approve");

        assertThat(approved.status()).as(approved.text()).isEqualTo(200);
        assertThat(approved.string("state")).isEqualTo("processing");
        assertThat(approved.at("attempts").get(0).path("psp").asString()).isEqualTo("psp-a");
    }

    private Http.Response decide(String paymentId, String idempotencyKey, String decision) {
        return http().post(
                "/admin/payments/" + paymentId + "/review-decision",
                Map.of("Idempotency-Key", idempotencyKey),
                "{\"decision\":\"%s\"}".formatted(decision));
    }

    /**
     * Takes both PSPs down and opens both circuits: one card payment goes to PSP A, the primary,
     * and is left unknown there; with A's circuit open the next goes to PSP B, and is left unknown
     * there too.
     */
    private void takeBothPspsDown(Merchant merchant) {
        pspCalls.fault(call -> true, call -> new PspResult.Unknown("PSP down"));
        for (String psp : List.of("psp-a", "psp-b")) {
            Http.Response left = createPayment(merchant, UUID.randomUUID().toString(), cardPayment(45_000, "card_ok"));
            assertThat(left.string("state")).as(left.text()).isEqualTo("authorization_unknown");
            assertThat(left.at("attempts").get(0).path("psp").asString()).isEqualTo(psp);
            unknown.add(() -> awaitState(merchant, left.string("id"), "captured"));
        }
        assertThat(circuitState("psp-a")).isEqualTo(PspCircuits.OPEN);
        assertThat(circuitState("psp-b")).isEqualTo(PspCircuits.OPEN);
    }

    private void awaitBothCircuitsClosed() {
        for (String psp : List.of("psp-a", "psp-b")) {
            await(() -> circuitState(psp), s -> s == PspCircuits.CLOSED, psp + "'s circuit to close");
        }
    }

    /** The PSP's circuit state, as the actuator exports it. */
    private double circuitState(String psp) {
        Http.Response metric = http().get("/actuator/metrics/" + PspCircuits.METRIC + "?tag=psp:" + psp);
        assertThat(metric.status()).as(metric.text()).isEqualTo(200);
        return metric.at("measurements").path(0).path("value").asDouble();
    }
}
