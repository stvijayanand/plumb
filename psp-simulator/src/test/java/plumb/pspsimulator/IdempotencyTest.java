package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;
import static plumb.pspsimulator.CardPaymentsTest.assertRejected;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import plumb.pspsimulator.SimulatorInstance.Response;

class IdempotencyTest extends SharedSimulatorTest {

    @Test
    void aResendReturnsTheOriginalResultWithoutRunningAgain() {
        String attempt = attempt();

        Response first = psp.authorize(attempt, 10_000, "card_ok");
        Response resend = psp.authorize(attempt, 10_000, "card_ok");

        assertThat(resend.status()).isEqualTo(200);
        assertThat(resend.body()).isEqualTo(first.body());
        assertThat(psp.facts(attempt)).hasSize(1);
    }

    @Test
    void theSameKeyWithADifferentBodyIsRejected() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");

        assertRejected(psp.authorize(attempt, 20_000, "card_ok"), "idempotency_key_reused");
        assertThat(psp.payment(attempt).number("payment", "amount")).isEqualTo(10_000);
    }

    @Test
    void theSameKeyOnAnotherOperationIsRejected() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");

        Response r =
                psp.post(
                        "/v1/card/void",
                        attempt + ":authorize",
                        "{\"attemptId\":\"%s\"}".formatted(attempt));

        assertRejected(r, "idempotency_key_reused");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("authorized");
    }

    @Test
    void aStateRejectionIsStoredAndReplayed() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");
        assertRejected(psp.capture(attempt, 10_001), "capture_exceeds_authorized");

        assertRejected(psp.capture(attempt, 10_001), "capture_exceeds_authorized");
    }

    @Test
    void aCallForAPaymentItHasNotSeenIsNotStored() {
        String attempt = attempt();
        assertRejected(psp.capture(attempt, 10_000), "no_payment");
        psp.authorize(attempt, 10_000, "card_ok");

        Response resend = psp.capture(attempt, 10_000);

        assertThat(resend.status()).isEqualTo(200);
        assertThat(resend.text("payment", "state")).isEqualTo("captured");
    }

    @Test
    void aBodyWithAnUnknownFieldIsInvalid() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");

        Response r =
                psp.post(
                        "/v1/card/authorize",
                        attempt + ":authorize",
                        "{\"attemptId\":\"%s\",\"amount\":10000,\"currency\":\"USD\",\"cardToken\":\"card_ok\",\"note\":\"x\"}"
                                .formatted(attempt));

        assertThat(r.status()).isEqualTo(400);
        assertThat(r.text("reason")).isEqualTo("unknown_field");
    }

    @Test
    void aDeclineIsStoredAndReplayed() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_hard_decline");

        Response resend = psp.authorize(attempt, 10_000, "card_hard_decline");

        assertThat(resend.status()).isEqualTo(402);
        assertThat(resend.text("decline")).isEqualTo("hard");
    }

    @Test
    void aKeyInFlightGetsRetryLaterAtOnce() {
        String attempt = attempt();

        // Whichever of the two arrives first stays in flight past the client timeout; the other
        // finds its key in flight.
        CompletableFuture<Response> one =
                CompletableFuture.supplyAsync(() -> psp.authorize(attempt, 10_000, "card_in_flight_on_authorize"));
        Response two = psp.authorize(attempt, 10_000, "card_in_flight_on_authorize");
        List<Response> both = List.of(one.join(), two);

        Response retryLater = both.stream().filter(r -> !r.timedOut()).findFirst().orElseThrow();
        assertThat(both).filteredOn(Response::timedOut).hasSize(1);
        assertThat(retryLater.status()).isEqualTo(429);
        assertThat(retryLater.text("reason")).isEqualTo("key_in_flight");
        assertThat(retryLater.headers().firstValue("Retry-After")).hasValue("1");

        // Once the call lands, a resend gets its result.
        WebhookReceiver.await(
                () -> psp.payment(attempt).status() == 200, "the in-flight authorize to complete");
        Response resend = psp.authorize(attempt, 10_000, "card_in_flight_on_authorize");
        assertThat(resend.status()).isEqualTo(200);
        assertThat(resend.text("payment", "state")).isEqualTo("authorized");
        assertThat(psp.facts(attempt)).hasSize(1);
    }
}
