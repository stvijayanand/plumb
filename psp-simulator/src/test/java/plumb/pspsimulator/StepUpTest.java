package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;
import static plumb.pspsimulator.CardPaymentsTest.assertRejected;

import org.junit.jupiter.api.Test;
import plumb.pspsimulator.SimulatorInstance.Response;

/** Step-up inside authorize (ADR 0008): ActionRequired, then a PSP fact resolves it. */
class StepUpTest extends SharedSimulatorTest {

    @Test
    void anAuthorizeAskingForStepUpAnswersActionRequired() {
        String attempt = attempt();

        Response r = psp.authorizeWithStepUp(attempt, 10_000, "card_ok");

        assertThat(r.status()).isEqualTo(202);
        assertThat(r.text("nextAction")).isEqualTo("authenticate_payer");
        assertThat(r.text("payment", "state")).isEqualTo("awaiting_step_up");
        assertThat(r.at("fact").isMissingNode()).isTrue();
        assertThat(psp.facts(attempt)).isEmpty();
    }

    @Test
    void aPassedStepUpAuthorizes() {
        String attempt = attempt();
        psp.authorizeWithStepUp(attempt, 10_000, "card_ok");

        Response r = psp.stepUp(attempt, "passed");

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.text("payment", "state")).isEqualTo("authorized");
        assertThat(r.text("fact", "type")).isEqualTo("authorized");
        assertThat(receiver.awaitAcknowledged(attempt, 1).get(0).type()).isEqualTo("authorized");
        assertThat(psp.capture(attempt, 10_000).status()).isEqualTo(200);
    }

    @Test
    void aFailedStepUpFailsThePayment() {
        String attempt = attempt();
        psp.authorizeWithStepUp(attempt, 10_000, "card_ok");

        Response r = psp.stepUp(attempt, "failed");

        assertThat(r.text("payment", "state")).isEqualTo("failed");
        assertThat(r.text("fact", "type")).isEqualTo("authentication_failed");
        assertRejected(psp.capture(attempt, 10_000), "payment_failed");
    }

    @Test
    void thePspGivesUpAfterFifteenMinutes() {
        String attempt = attempt();
        psp.authorizeWithStepUp(attempt, 10_000, "card_ok");

        psp.advance("PT14M59S");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("awaiting_step_up");
        Response moved = psp.advance("PT1S");

        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("failed");
        WebhookReceiver.Delivery gaveUp = receiver.awaitAcknowledged(attempt, 1).get(0);
        assertThat(gaveUp.type()).isEqualTo("authentication_failed");
        assertThat(gaveUp.fact().path("occurredAt").asString()).isEqualTo("2027-01-04T15:15:00Z");
        assertThat(moved.at("emittedEventIds").get(0).asString()).isEqualTo(gaveUp.eventId());
        assertThat(psp.stepUp(attempt, "passed").status()).isEqualTo(409);
    }

    @Test
    void captureWaitsForStepUp() {
        String attempt = attempt();
        psp.authorizeWithStepUp(attempt, 10_000, "card_ok");

        assertRejected(psp.capture(attempt, 10_000), "awaiting_step_up");
        assertRejected(psp.voidPayment(attempt), "awaiting_step_up");
    }

    @Test
    void aDeclineTokenDeclinesBeforeStepUp() {
        Response r = psp.authorizeWithStepUp(attempt(), 10_000, "card_hard_decline");

        assertThat(r.status()).isEqualTo(402);
    }

    @Test
    void stepUpForAPaymentItHasNotSeenIsNoRecord() {
        assertThat(psp.stepUp(attempt(), "passed").status()).isEqualTo(404);
        assertThat(psp.stepUp(attempt(), "maybe").status()).isEqualTo(400);
    }
}
