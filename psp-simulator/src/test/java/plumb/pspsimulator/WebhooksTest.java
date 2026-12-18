package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import plumb.pspsimulator.SimulatorInstance.Response;
import plumb.pspsimulator.WebhookReceiver.Delivery;
import tools.jackson.databind.JsonNode;

class WebhooksTest extends SharedSimulatorTest {

    @Test
    void deliversAFactForEveryChangeIncludingThoseAnsweredSynchronously() {
        String attempt = attempt();
        String refund = refundId();
        String reference = psp.authorize(attempt, 10_000, "card_ok").text("payment", "pspReference");
        psp.capture(attempt, 10_000);
        String refundReference = psp.refund(refund, attempt, 4_000).text("refund", "pspReference");

        List<Delivery> deliveries = receiver.awaitAcknowledged(attempt, 3);

        assertThat(deliveries)
                .extracting(Delivery::type)
                .containsExactly("authorized", "captured", "refund_succeeded");
        assertThat(deliveries).extracting(Delivery::eventId).doesNotHaveDuplicates();
        JsonNode authorized = deliveries.get(0).fact();
        assertThat(authorized.path("psp").asString()).isEqualTo("psp-a");
        assertThat(authorized.path("attemptId").asString()).isEqualTo(attempt);
        assertThat(authorized.path("pspReference").asString()).isEqualTo(reference);
        assertThat(authorized.path("amount").asLong()).isEqualTo(10_000);
        assertThat(authorized.path("currency").asString()).isEqualTo("USD");
        assertThat(authorized.path("occurredAt").asString()).isEqualTo("2027-01-04T15:00:00Z");
        JsonNode captured = deliveries.get(1).fact();
        assertThat(captured.path("paymentAmount").asLong()).isEqualTo(10_000);
        assertThat(captured.path("capturedAmount").asLong()).isEqualTo(10_000);
        assertThat(captured.path("refundedAmount").asLong()).isZero();
        JsonNode refunded = deliveries.get(2).fact();
        assertThat(refunded.path("refundId").asString()).isEqualTo(refund);
        assertThat(refunded.path("pspReference").asString()).isEqualTo(refundReference);
        assertThat(refunded.path("amount").asLong()).isEqualTo(4_000);
        assertThat(refunded.path("refundedAmount").asLong()).isEqualTo(4_000);
    }

    @Test
    void theAnswerCarriesTheSameFactAsTheWebhook() {
        String attempt = attempt();
        JsonNode answered = psp.authorize(attempt, 10_000, "card_ok").at("fact");

        assertThat(receiver.awaitAcknowledged(attempt, 1).get(0).fact()).isEqualTo(answered);
    }

    @Test
    void signsEachWebhookWithTheInstanceSecret() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");

        Delivery delivery = receiver.awaitAcknowledged(attempt, 1).get(0);

        assertThat(delivery.verifiesWith(SimulatorInstance.SECRET)).isTrue();
        assertThat(delivery.verifiesWith("whsec_someone_else")).isFalse();
    }

    @Test
    void retriesUntilTheReceiverAcknowledges() {
        receiver.failNext(2);
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");

        receiver.awaitAcknowledged(attempt, 1);

        List<Delivery> tries = receiver.deliveriesFor(attempt);
        assertThat(tries).extracting(Delivery::acknowledged).containsExactly(false, false, true);
        assertThat(tries).extracting(Delivery::eventId).containsOnly(tries.get(0).eventId());
        assertThat(psp.facts(attempt).get(0).path("delivery").asString()).isEqualTo("delivered");
    }

    @Test
    void givesUpAfterTheAttemptLimitAndListsTheFactAsUndelivered() {
        receiver.failAll(true);
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");

        WebhookReceiver.await(() -> !psp.undeliveredFacts(attempt).isEmpty(), "the fact to be undelivered");

        assertThat(receiver.deliveriesFor(attempt)).hasSize(3); // simulator.webhook.max-deliveries
        assertThat(psp.undeliveredFacts(attempt).get(0).path("fact").path("type").asString())
                .isEqualTo("authorized");
    }

    @Test
    void theDuplicateScenarioDeliversEveryFactTwiceWithTheSameEventId() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_duplicate_webhooks");
        psp.capture(attempt, 10_000);

        List<Delivery> deliveries = receiver.awaitAcknowledged(attempt, 4);

        assertThat(deliveries)
                .extracting(Delivery::type)
                .containsExactly("authorized", "authorized", "captured", "captured");
        assertThat(deliveries.get(0).eventId()).isEqualTo(deliveries.get(1).eventId());
        assertThat(deliveries.get(2).eventId()).isEqualTo(deliveries.get(3).eventId());
        assertThat(psp.facts(attempt)).hasSize(2);
    }

    @Test
    void theOutOfOrderScenarioDeliversCapturedBeforeAuthorized() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_out_of_order_webhooks");
        assertThat(psp.facts(attempt).get(0).path("delivery").asString()).isEqualTo("held");

        psp.capture(attempt, 10_000);

        assertThat(receiver.awaitAcknowledged(attempt, 2))
                .extracting(Delivery::type)
                .containsExactly("captured", "authorized");
    }

    @Test
    void theUnrequestedCaptureScenarioCapturesOnItsOwnRightAfterAuthorizing() {
        String attempt = attempt();
        Response authorized = psp.authorize(attempt, 10_000, "card_unrequested_capture");

        // The answer reports the authorization Plumb asked for; a capture it never asked for follows.
        assertThat(authorized.status()).isEqualTo(200);
        assertThat(authorized.text("fact", "type")).isEqualTo("authorized");
        List<Delivery> deliveries = receiver.awaitAcknowledged(attempt, 2);
        assertThat(deliveries).extracting(Delivery::type).containsExactly("authorized", "captured");
        assertThat(deliveries.get(1).fact().path("capturedAmount").asLong()).isEqualTo(10_000);
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("captured");
        // A capture Plumb then sends finds the payment already captured.
        assertThat(psp.capture(attempt, 10_000).text("reason")).isEqualTo("already_captured");
    }

    @Test
    void aHeldFactIsReleasedWhenTheClockMoves() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_out_of_order_webhooks"); // never captured

        psp.advance("PT1M");

        assertThat(receiver.awaitAcknowledged(attempt, 1))
                .extracting(Delivery::type)
                .containsExactly("authorized");
    }

    @Test
    void anInstanceWithNoWebhookUrlRecordsItsFactsWithoutDeliveringThem() {
        try (SimulatorInstance alone = SimulatorInstance.start("psp-alone", null)) {
            String attempt = attempt();
            alone.authorize(attempt, 10_000, "card_ok");

            List<JsonNode> facts = alone.facts(attempt);

            assertThat(facts).hasSize(1);
            assertThat(facts.get(0).path("fact").path("type").asString()).isEqualTo("authorized");
            assertThat(facts.get(0).path("delivery").asString()).isEqualTo("not_sent");
        }
    }
}
