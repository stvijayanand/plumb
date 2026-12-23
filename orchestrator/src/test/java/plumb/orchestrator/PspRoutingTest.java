package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * PSP routing (#136, ADR 0008): each method has an ordered list of PSPs, primary first, and each
 * PSP declares the methods it supports. The router picks the attempt's PSP in T2, once its risk
 * outcome sends it on to a PSP, and every later call on the attempt stays with that PSP.
 *
 * <p>Its application context is its own: PSP A, the primary, supports card only, so ACH is routed
 * to PSP B. The risk deadline is the real 100 ms, so a risk call can time out, with a circuit
 * breaker that never opens here.
 */
@DirtiesContext
@TestPropertySource(
        properties = {
            "plumb.orchestrator.risk.deadline=100ms",
            "plumb.orchestrator.risk.circuit-breaker.failure-threshold=1000",
            "plumb.orchestrator.psps.psp-a.methods=card",
            "plumb.orchestrator.psps.psp-b.methods=card, ach",
            "plumb.orchestrator.routing.card=psp-a, psp-b",
            "plumb.orchestrator.routing.ach=psp-b"
        })
class PspRoutingTest extends OrchestratorTestBase {

    @Test
    void anAchPaymentGoesOnlyToAPspThatSupportsAch() {
        Merchant merchant = newMerchant("new");

        Http.Response ach = createPayment(merchant, UUID.randomUUID().toString(), achPayment(20_000, "bank_ok"));
        Http.Response card = createPayment(merchant, UUID.randomUUID().toString(), cardPayment(20_000, "card_ok"));

        assertThat(ach.status()).as(ach.text()).isEqualTo(201);
        JsonNode achAttempt = ach.at("attempts").get(0);
        assertThat(achAttempt.path("psp").asString()).isEqualTo("psp-b");
        String achAttemptId = achAttempt.path("id").asString();
        assertThat(Simulators.PSP_B.admin().factTypes(achAttemptId)).containsExactly("debit_processing");
        assertThat(Simulators.PSP_A.admin().facts(achAttemptId)).isEmpty();
        assertThat(card.status()).as(card.text()).isEqualTo(201);
        assertThat(card.at("attempts").get(0).path("psp").asString()).isEqualTo("psp-a");
    }

    /** An attempt that ends at risk made no PSP call, so has no PSP; one that went on shows its PSP. */
    @Test
    void anAttemptEndedAtRiskHasNoPspAndOneThatReachedAPspShowsIt() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.DECLINE));

        Http.Response declined = createPayment(merchant, UUID.randomUUID().toString(), cardPayment(20_000, "card_ok"));

        assertThat(declined.status()).as(declined.text()).isEqualTo(402);
        JsonNode declinedAttempt = getPayment(merchant, declined.string("paymentId")).at("attempts").get(0);
        assertThat(declinedAttempt.path("state").asString()).isEqualTo("declined");
        assertThat(declinedAttempt.path("psp").isNull()).isTrue();

        // The fallback declines an ACH payment over the cap: uncounted, and no PSP. The retry with
        // the same key opens a second attempt, routed in its own T2.
        risk.script(merchant.id(), request -> RiskFallbackTest.later(RiskDecision.APPROVE));
        String key = UUID.randomUUID().toString();
        String body = achPayment(500_001, "bank_ok");
        Http.Response rejected = createPayment(merchant, key, body);

        assertThat(rejected.status()).as(rejected.text()).isEqualTo(503);
        String paymentId = rejected.string("paymentId");
        JsonNode uncounted = getPayment(merchant, paymentId).at("attempts").get(0);
        assertThat(uncounted.path("uncountedReason").asString()).isEqualTo("RISK_UNAVAILABLE");
        assertThat(uncounted.path("psp").isNull()).isTrue();

        risk.script(merchant.id(), request -> Optional.of(RiskDecision.APPROVE));
        Http.Response retried = createPayment(merchant, key, body);

        assertThat(retried.status()).as(retried.text()).isEqualTo(201);
        assertThat(retried.at("attempts").get(0).path("psp").isNull()).isTrue();
        assertThat(retried.at("attempts").get(1).path("psp").asString()).isEqualTo("psp-b");
        assertThat(paymentEvents(paymentId))
                .filteredOn(e -> e.type().equals("attempt.updated"))
                .extracting(e -> e.payload().path("state").asString() + " " + e.payload().path("psp").asString(null))
                .containsExactly(
                        "created null", "declined null", "created null", "submitting psp-b", "processing psp-b");
    }

    /**
     * An ACH payment held for review makes no PSP call until an analyst approves it, so it is
     * routed then, right before the submit: declined in review, it never has a PSP.
     */
    @Test
    void anAchPaymentInReviewIsRoutedOnlyWhenAnAnalystApprovesIt() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));
        Http.Response toApprove =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(80_000, "bank_ok"));
        Http.Response toDecline =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(80_000, "bank_ok"));

        assertThat(toApprove.string("state")).isEqualTo("in_review");
        assertThat(toApprove.at("attempts").get(0).path("psp").isNull()).as("not routed in review").isTrue();

        Http.Response approved = decide(toApprove.string("id"), "approve");
        Http.Response declined = decide(toDecline.string("id"), "decline");

        assertThat(approved.status()).as(approved.text()).isEqualTo(200);
        assertThat(approved.string("state")).isEqualTo("processing");
        String attemptId = approved.at("attempts").get(0).path("id").asString();
        assertThat(approved.at("attempts").get(0).path("psp").asString()).isEqualTo("psp-b");
        assertThat(Simulators.PSP_B.admin().factTypes(attemptId)).containsExactly("debit_processing");
        assertThat(declined.status()).as(declined.text()).isEqualTo(200);
        assertThat(declined.string("state")).isEqualTo("canceled");
        assertThat(declined.at("attempts").get(0).path("psp").isNull()).isTrue();
    }

    /** A refund goes to the PSP of the attempt that captured the payment: here PSP B. */
    @Test
    void aRefundGoesToThePspOfTheAttemptThatCapturedThePayment() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(30_000, "bank_ok"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        advanceClock("P3D");
        awaitState(merchant, paymentId, "succeeded");

        Http.Response refund = refund(merchant, paymentId, UUID.randomUUID().toString(), 30_000);
        advanceClock("P4D");

        assertThat(refund.status()).as(refund.text()).isEqualTo(202);
        assertThat(getRefund(merchant, paymentId, refund.string("id")).string("state")).isEqualTo("succeeded");
        assertThat(Simulators.PSP_B.admin().factTypes(attemptId)).contains("refund_succeeded");
        assertThat(Simulators.PSP_A.admin().facts(attemptId)).isEmpty();
        JsonNode refundEntry = ledgerEvents(merchant.id()).getLast().payload();
        assertThat(refundEntry.path("kind").asString()).isEqualTo("REFUND");
        assertThat(lines(refundEntry)).contains("CREDIT PSP_CLEARING psp-b 30000");
        assertThat(paymentEvents(paymentId))
                .filteredOn(e -> e.type().equals("refund.updated"))
                .extracting(e -> e.payload().path("psp").asString())
                .containsOnly("psp-b");
    }

    private Http.Response decide(String paymentId, String decision) {
        return http().post(
                "/admin/payments/" + paymentId + "/review-decision",
                Map.of("Idempotency-Key", UUID.randomUUID().toString()),
                "{\"decision\":\"%s\"}".formatted(decision));
    }
}
