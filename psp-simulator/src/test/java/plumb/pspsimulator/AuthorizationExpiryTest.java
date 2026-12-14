package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;
import static plumb.pspsimulator.CardPaymentsTest.assertRejected;

import org.junit.jupiter.api.Test;

/** An authorization not captured or voided within 7 calendar days expires. */
class AuthorizationExpiryTest extends SharedSimulatorTest {

    @Test
    void anUncapturedAuthorizationExpiresAfterSevenDays() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");

        psp.advance("PT167H59M59S");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("authorized");
        psp.advance("PT1S");

        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("expired");
        WebhookReceiver.Delivery expired = receiver.awaitAcknowledged(attempt, 2).get(1);
        assertThat(expired.type()).isEqualTo("expired");
        assertThat(expired.fact().path("occurredAt").asString()).isEqualTo("2027-01-11T15:00:00Z");
    }

    @Test
    void aCaptureOrVoidAfterExpiryIsRejected() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");
        psp.advance("P8D");

        assertRejected(psp.capture(attempt, 10_000), "authorization_expired");
        assertRejected(psp.voidPayment(attempt), "authorization_expired");
    }

    @Test
    void capturedAndVoidedPaymentsDontExpire() {
        String captured = attempt();
        String voided = attempt();
        psp.authorize(captured, 10_000, "card_ok");
        psp.capture(captured, 10_000);
        psp.authorize(voided, 10_000, "card_ok");
        psp.voidPayment(voided);

        psp.advance("P30D");

        assertThat(psp.payment(captured).text("payment", "state")).isEqualTo("captured");
        assertThat(psp.payment(voided).text("payment", "state")).isEqualTo("voided");
    }

    @Test
    void expiryCountsFromAPassedStepUp() {
        String attempt = attempt();
        psp.authorizeWithStepUp(attempt, 10_000, "card_ok");
        psp.advance("PT10M");
        psp.stepUp(attempt, "passed");

        psp.advance("PT167H59M");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("authorized");
        psp.advance("PT10M");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("expired");
    }
}
