package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Review (#100): a risk outcome that holds a payment until an analyst decides through the admin
 * API. A card is authorized and waits <i>in review</i>, its capture held; approve moves it to
 * <i>authorized</i>, and the capture worker captures it; decline voids it. An ACH payment waits
 * <i>in review</i> before submit; approve submits the debit; decline cancels it.
 */
class ReviewTest extends OrchestratorTestBase {

    @Test
    void aCardInReviewIsCapturedOnlyAfterAnAnalystApproves() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(40_000, "card_ok"));

        assertThat(created.status()).as(created.text()).isEqualTo(201);
        assertThat(created.string("state")).isEqualTo("in_review");
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        assertThat(created.at("attempts").get(0).path("riskOutcome").path("value").asString())
                .isEqualTo("review");
        // Authorized at the PSP, with its pending entry, but held: the capture worker leaves it.
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized");
        sleepPastCaptureWorker();
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("in_review");
        assertThat(ledgerKinds(merchant)).containsExactly("AUTHORIZATION");

        Http.Response approved = decide(paymentId, UUID.randomUUID().toString(), "approve");

        assertThat(approved.status()).as(approved.text()).isEqualTo(200);
        awaitState(merchant, paymentId, "captured");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "captured");
        assertThat(ledgerKinds(merchant)).containsExactly("AUTHORIZATION", "CAPTURE");
    }

    @Test
    void aCardInReviewThatAnAnalystDeclinesIsVoided() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(12_500, "card_ok"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        Http.Response declined = decide(paymentId, UUID.randomUUID().toString(), "decline");

        assertThat(declined.status()).as(declined.text()).isEqualTo(200);
        assertThat(declined.string("state")).isEqualTo("voided");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "voided");
        assertThat(ledgerKinds(merchant)).containsExactly("AUTHORIZATION", "VOID");
    }

    @Test
    void anAchPaymentInReviewIsSubmittedOnlyAfterAnAnalystApproves() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(80_000, "bank_ok"));

        assertThat(created.status()).as(created.text()).isEqualTo(201);
        assertThat(created.string("state")).isEqualTo("in_review");
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        assertThat(Simulators.PSP_A.admin().facts(attemptId)).as("nothing submitted yet").isEmpty();

        Http.Response approved = decide(paymentId, UUID.randomUUID().toString(), "approve");

        assertThat(approved.status()).as(approved.text()).isEqualTo(200);
        assertThat(approved.string("state")).isEqualTo("processing");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("debit_processing");
    }

    /** ACH has no step up at the PSP: a step-up outcome holds the payment for review instead. */
    @Test
    void anAchPaymentWhoseRiskOutcomeIsStepUpGoesToReview() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.STEP_UP));

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(80_000, "bank_ok"));

        assertThat(created.status()).as(created.text()).isEqualTo(201);
        assertThat(created.string("state")).isEqualTo("in_review");
        assertThat(created.at("attempts").get(0).path("riskOutcome").path("value").asString())
                .isEqualTo("step_up");
    }

    @Test
    void anAchPaymentInReviewThatAnAnalystDeclinesIsCanceledWithNoPspCall() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(80_000, "bank_ok"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        Http.Response declined = decide(paymentId, UUID.randomUUID().toString(), "decline");

        assertThat(declined.status()).as(declined.text()).isEqualTo(200);
        assertThat(declined.string("state")).isEqualTo("canceled");
        assertThat(Simulators.PSP_A.admin().facts(attemptId)).isEmpty();
        assertThat(ledgerEvents(merchant.id())).isEmpty();
    }

    @Test
    void aDecisionOnAPaymentNotInReviewIsRejectedAndChangesNothing() {
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(5_000, "bank_ok"))
                        .string("id");
        String key = UUID.randomUUID().toString();

        Http.Response rejected = decide(paymentId, key, "approve");

        assertThat(rejected.status()).as(rejected.text()).isEqualTo(409);
        assertThat(rejected.string("error")).isEqualTo("payment_not_in_review");
        assertThat(rejected.string("reason")).isEqualTo("processing");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("processing");
        // Saved, like any business 4xx, and replayed.
        assertThat(decide(paymentId, key, "approve").text()).isEqualTo(rejected.text());
    }

    @Test
    void aReplayedDecisionGetsTheSavedResponseAndDecidesOnce() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(80_000, "bank_ok"))
                        .string("id");
        String key = UUID.randomUUID().toString();

        Http.Response first = decide(paymentId, key, "decline");
        Http.Response replay = decide(paymentId, key, "decline");
        Http.Response reused = decide(paymentId, key, "approve");

        assertThat(replay.text()).isEqualTo(first.text());
        assertThat(reused.status()).as(reused.text()).isEqualTo(422);
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("canceled");
    }

    @Test
    void aDecisionOnAnUnknownPaymentIsNotFoundAndAnUnknownDecisionIsInvalid() {
        assertThat(decide(UUID.randomUUID().toString(), UUID.randomUUID().toString(), "approve").status())
                .isEqualTo(404);
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(80_000, "bank_ok"))
                        .string("id");

        Http.Response invalid = decide(paymentId, UUID.randomUUID().toString(), "escalate");

        assertThat(invalid.status()).as(invalid.text()).isEqualTo(400);
        assertThat(invalid.string("reason")).isEqualTo("unknown_decision");
    }

    Http.Response decide(String paymentId, String idempotencyKey, String decision) {
        return http().post(
                        "/admin/payments/" + paymentId + "/review-decision",
                        Map.of("Idempotency-Key", idempotencyKey),
                        "{\"decision\":\"%s\"}".formatted(decision));
    }

    List<String> ledgerKinds(Merchant merchant) {
        return ledgerEvents(merchant.id()).stream().map(e -> e.payload().path("kind").asString()).toList();
    }

    /** Long enough for several capture worker runs (every 50 ms here). */
    static void sleepPastCaptureWorker() {
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
