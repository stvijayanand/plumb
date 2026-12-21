package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import plumb.testsupport.PlumbKafka;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The orchestrator runs the outbox relay as one more worker (ADR 0009, #125): a payment's events
 * reach Kafka as a consumer reads them, keyed by the payment, and its ledger entries' events keyed
 * by its merchant, each key's in version order. Its lag (#129) is exported through the actuator.
 */
class OutboxRelayTest extends OrchestratorTestBase {

    static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void aCapturedPaymentsEventsAndItsLedgerEntriesReachKafkaInVersionOrder() {
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(100_000, "card_ok"))
                        .string("id");
        awaitState(merchant, paymentId, "captured");

        List<JsonNode> payments = await(() -> envelopes("payments", paymentId), e -> e.size() >= 10, "10 payments events");
        List<JsonNode> entries =
                await(() -> envelopes("ledger.entries", merchant.id()), e -> e.size() >= 2, "2 ledger.entries events");

        assertThat(payments)
                .extracting(e -> e.path("type").asString() + " " + e.path("payload").path("state").asString())
                .containsExactly(
                        "attempt.updated created",
                        "payment.updated created",
                        "attempt.updated authorizing",
                        "payment.updated authorizing",
                        "attempt.updated authorized",
                        "payment.updated authorized",
                        "attempt.updated capturing",
                        "payment.updated capturing",
                        "attempt.updated captured",
                        "payment.updated captured");
        assertThat(payments).extracting(e -> e.path("aggregate_version").asLong())
                .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
        assertThat(entries)
                .extracting(e -> e.path("payload").path("business_key").asString())
                .containsExactly("payment:" + paymentId + ":authorization", "payment:" + paymentId + ":capture");
        assertThat(entries).extracting(e -> e.path("aggregate_version").asLong()).containsExactly(1L, 2L);
    }

    @Test
    void theRelayLagIsExportedThroughTheActuatorInSeconds() {
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(100_000, "card_ok"))
                        .string("id");
        awaitState(merchant, paymentId, "captured");

        // The relay keeps up, so the oldest unpublished row is never much older than a poll.
        Http.Response lag =
                await(
                        () -> http().get("/actuator/metrics/outbox.oldest_unpublished_age"),
                        r -> r.status() != 200 || r.at("measurements").path(0).path("value").asDouble() < 1,
                        "the relay lag under a second");

        assertThat(lag.status()).as(lag.text()).isEqualTo(200);
        assertThat(lag.string("name")).isEqualTo("outbox.oldest_unpublished_age");
        assertThat(lag.string("baseUnit")).isEqualTo("seconds");
        assertThat(lag.at("measurements").path(0).path("statistic").asString()).isEqualTo("VALUE");
        assertThat(lag.at("measurements").path(0).path("value").asDouble()).isBetween(0.0, 1.0);
    }

    /** The envelopes of the topic's records with this key, in the order they were sent. */
    private static List<JsonNode> envelopes(String topic, String key) {
        return PlumbKafka.records(topic).stream()
                .filter(r -> key.equals(r.key()))
                .map(ConsumerRecord::value)
                .map(JSON::readTree)
                .toList();
    }
}
