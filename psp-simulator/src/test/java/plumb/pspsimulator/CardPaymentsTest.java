package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import plumb.pspsimulator.SimulatorInstance.Response;

class CardPaymentsTest extends SharedSimulatorTest {

    @Test
    void authorizeHoldsTheFundsAndReturnsThePspReference() {
        String attempt = attempt();

        Response r = psp.authorize(attempt, 10_000, "card_ok");

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.text("psp")).isEqualTo("psp-a");
        assertThat(r.text("payment", "attemptId")).isEqualTo(attempt);
        assertThat(r.text("payment", "method")).isEqualTo("card");
        assertThat(r.text("payment", "state")).isEqualTo("authorized");
        assertThat(r.number("payment", "amount")).isEqualTo(10_000);
        assertThat(r.text("payment", "currency")).isEqualTo("USD");
        assertThat(r.text("payment", "pspReference")).isNotBlank();
        assertThat(r.text("fact", "type")).isEqualTo("authorized");
        assertThat(r.text("fact", "pspReference")).isEqualTo(r.text("payment", "pspReference"));
    }

    @Test
    void capturesPartOfTheAuthorizedAmount() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");

        Response r = psp.capture(attempt, 7_500);

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.text("payment", "state")).isEqualTo("captured");
        assertThat(r.number("payment", "capturedAmount")).isEqualTo(7_500);
        assertThat(r.text("fact", "type")).isEqualTo("captured");
        assertThat(r.number("fact", "amount")).isEqualTo(7_500);
    }

    @Test
    void rejectsACaptureAboveTheAuthorizedAmountAndChangesNothing() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");

        Response r = psp.capture(attempt, 10_001);

        assertRejected(r, "capture_exceeds_authorized");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("authorized");
        assertThat(psp.facts(attempt)).hasSize(1);
    }

    @Test
    void rejectsASecondCapture() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");
        psp.capture(attempt, 5_000);

        Response second =
                psp.post(
                        "/v1/card/capture",
                        attempt + ":capture-again",
                        "{\"attemptId\":\"%s\",\"amount\":5000,\"currency\":\"USD\"}".formatted(attempt));

        assertRejected(second, "already_captured");
        assertThat(psp.payment(attempt).number("payment", "capturedAmount")).isEqualTo(5_000);
    }

    @Test
    void rejectsACaptureAfterAVoid() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");
        psp.voidPayment(attempt);

        assertRejected(psp.capture(attempt, 10_000), "payment_voided");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("voided");
    }

    @Test
    void voidsAnAuthorizationThatWasNotCaptured() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");

        Response r = psp.voidPayment(attempt);

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.text("payment", "state")).isEqualTo("voided");
        assertThat(r.text("fact", "type")).isEqualTo("voided");
    }

    @Test
    void rejectsAVoidAfterCapture() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");
        psp.capture(attempt, 10_000);

        assertRejected(psp.voidPayment(attempt), "already_captured");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("captured");
    }

    @Test
    void rejectsACaptureForAnAttemptItHasNeverSeen() {
        assertRejected(psp.capture(attempt(), 100), "no_payment");
    }

    @Test
    void rejectsAnInvalidRequestWithA400() {
        String attempt = attempt();

        assertInvalid(
                psp.post(
                        "/v1/card/authorize",
                        attempt + ":authorize",
                        "{\"attemptId\":\"%s\",\"amount\":100,\"currency\":\"EUR\",\"cardToken\":\"card_ok\"}"
                                .formatted(attempt)),
                "currency_not_supported");
        assertInvalid(psp.authorize(attempt, 0, "card_ok"), "amount_not_positive");
        assertInvalid(psp.authorize(attempt, 100, "no_such_token"), "unknown_card_token");
        assertInvalid(psp.authorize(attempt, 100, "bank_ok"), "unknown_card_token");
        assertInvalid(
                psp.post(
                        "/v1/card/authorize",
                        null,
                        "{\"attemptId\":\"%s\",\"amount\":100,\"currency\":\"USD\",\"cardToken\":\"card_ok\"}"
                                .formatted(attempt)),
                "missing_idempotency_key");
        assertInvalid(psp.post("/v1/card/authorize", attempt + ":authorize", "{not json"), "malformed_body");

        assertThat(psp.payment(attempt).status()).isEqualTo(404);
    }

    static void assertRejected(Response r, String reason) {
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.text("error")).isEqualTo("rejected");
        assertThat(r.text("reason")).isEqualTo(reason);
    }

    static void assertInvalid(Response r, String reason) {
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.text("error")).isEqualTo("invalid_request");
        assertThat(r.text("reason")).isEqualTo(reason);
    }
}
