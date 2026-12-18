package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Card step up (#100): the card is authorized with payer authentication, and the payment waits
 * <i>awaiting step up</i>. The payer's outcome reaches the PSP (the simulator's admin step-up call),
 * and the orchestrator applies the fact that follows, by webhook: passed authorizes the card, which
 * the capture worker captures; failed fails the payment. With no outcome, the PSP gives up after 15
 * simulated minutes and the payment fails. Each counts as an attempt.
 */
class StepUpTest extends OrchestratorTestBase {

    @Test
    void aStepUpThatPassesEndsCaptured() {
        Merchant merchant = newMerchant("new");
        Http.Response created = stepUpPayment(merchant);
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        Http.Response passed = Simulators.PSP_A.admin().stepUp(attemptId, "passed");

        assertThat(passed.status()).as(passed.text()).isEqualTo(200);
        awaitState(merchant, paymentId, "captured");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "captured");
        assertThat(ledgerEvents(merchant.id())).extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE");
    }

    @Test
    void aStepUpThatFailsEndsFailedAndPostsNothing() {
        Merchant merchant = newMerchant("new");
        Http.Response created = stepUpPayment(merchant);
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        Simulators.PSP_A.admin().stepUp(attemptId, "failed");

        Http.Response failed = awaitState(merchant, paymentId, "failed");
        assertThat(failed.at("attempts").get(0).path("state").asString()).isEqualTo("failed");
        assertThat(failed.at("attempts").get(0).path("counted").asBoolean()).isTrue();
        assertThat(outcomes(awaitInboxSettled(Simulators.PSP_A, attemptId)))
                .containsExactly("authentication_failed:applied");
        assertThat(ledgerEvents(merchant.id())).isEmpty();
    }

    @Test
    void aStepUpAbandonedFor15SimulatedMinutesEndsFailed() {
        Merchant merchant = newMerchant("new");
        Http.Response created = stepUpPayment(merchant);
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        advanceClock("PT14M");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("awaiting_step_up");

        Http.Response advanced = advanceClock("PT1M");

        assertThat(advanced.status()).as(advanced.text()).isEqualTo(200);
        // The advance answers once the PSP's fact is in the inbox; the inbox worker applies it.
        Http.Response failed = awaitState(merchant, paymentId, "failed");
        assertThat(failed.at("attempts").get(0).path("counted").asBoolean()).isTrue();
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authentication_failed");
        assertThat(ledgerEvents(merchant.id())).isEmpty();
    }

    /** A card payment whose risk outcome is step up, as it stands once created: awaiting step up. */
    private Http.Response stepUpPayment(Merchant merchant) {
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.STEP_UP));
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(32_000, "card_ok"));
        assertThat(created.status()).as(created.text()).isEqualTo(202);
        assertThat(created.string("state")).isEqualTo("awaiting_step_up");
        assertThat(created.at("attempts").get(0).path("riskOutcome").path("value").asString())
                .isEqualTo("step_up");
        return created;
    }
}
