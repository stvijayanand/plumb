package plumb.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import plumb.testsupport.PlumbKafka;
import plumb.testsupport.PlumbPostgres;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The outbox relay (ADR 0009, #125) as a module that writes events and a Kafka consumer see it:
 * events appended through {@link Outbox}, the relay run, and the topics read back from a real
 * Kafka. Scheduling is off here, so the relay runs only when a test runs it. The context is closed
 * after the class, so its relay lets go of the advisory lock (#128) for the next class's relays.
 */
@DirtiesContext
@SpringBootTest(
        classes = OutboxRelayTest.TestApplication.class,
        properties = {"plumb.outbox.relay.topics=payments,ledger.entries", "plumb.outbox.relay.batch-size=7"})
class OutboxRelayTest {

    static final Instant NOW = Instant.parse("2027-01-04T09:30:00Z");

    static final JsonMapper JSON = JsonMapper.builder().build();

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(OutboxRelayConfiguration.class)
    static class TestApplication {

        @Bean
        Clock clock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    @DynamicPropertySource
    static void dependencies(DynamicPropertyRegistry registry) {
        PlumbPostgres.registerProperties(registry);
        PlumbKafka.registerProperties(registry);
    }

    @Autowired Outbox outbox;
    @Autowired OutboxRelay relay;
    @Autowired TransactionTemplate transactions;

    @Test
    void aPublishedRecordCarriesTheWholeEnvelopeKeyedByItsAggregate() {
        String paymentId = "pay-" + UUID.randomUUID();
        NewEvent event = event("payments", paymentId);
        transactions.executeWithoutResult(status -> outbox.append(event));

        relay.publishAll();

        List<ConsumerRecord<String, String>> records = records("payments", paymentId);
        assertThat(records).hasSize(1);
        assertThat(records.getFirst().key()).isEqualTo(paymentId);
        JsonNode envelope = JSON.readTree(records.getFirst().value());
        assertThat(envelope.properties().stream().map(Map.Entry::getKey).toList())
                .containsExactlyInAnyOrder(
                        "event_id", "type", "schema_version", "aggregate_type", "aggregate_id",
                        "aggregate_version", "occurred_at", "traceparent", "payload");
        assertThat(envelope.get("event_id").asString()).isEqualTo(event.eventId().toString());
        assertThat(envelope.get("type").asString()).isEqualTo("test.happened");
        assertThat(envelope.get("schema_version").asInt()).isEqualTo(1);
        assertThat(envelope.get("aggregate_type").asString()).isEqualTo("payment");
        assertThat(envelope.get("aggregate_id").asString()).isEqualTo(paymentId);
        assertThat(envelope.get("aggregate_version").asLong()).isEqualTo(1);
        assertThat(envelope.get("occurred_at").asString()).isEqualTo("2027-01-04T09:30:00Z");
        assertThat(envelope.get("traceparent").isNull()).isTrue();
        assertThat(envelope.get("payload").get("subject").asString()).isEqualTo(paymentId);
        assertThat(envelope.get("payload").get("amount").asLong()).isEqualTo(100);
    }

    @Test
    void eventsWrittenConcurrentlyArriveInEachKeysVersionOrderOnTheirTopics() throws Exception {
        List<String> payments = List.of(id("pay"), id("pay"), id("pay"));
        List<String> ledgers = List.of(id("merchant"), id("merchant"));
        int writers = 8;
        int transactionsEach = 6;
        AtomicBoolean writing = new AtomicBoolean(true);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService threads = Executors.newFixedThreadPool(writers + 1)) {
            List<Future<?>> written = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                written.add(
                        threads.submit(
                                () -> {
                                    start.await();
                                    for (int t = 0; t < transactionsEach; t++) {
                                        ThreadLocalRandom random = ThreadLocalRandom.current();
                                        String payment = payments.get(random.nextInt(payments.size()));
                                        String ledger = ledgers.get(random.nextInt(ledgers.size()));
                                        transactions.executeWithoutResult(
                                                status ->
                                                        outbox.append(
                                                                List.of(
                                                                        event("payments", payment),
                                                                        event("ledger.entries", ledger),
                                                                        event("payments", payment))));
                                    }
                                    return null;
                                }));
            }
            // The relay polls while the writers write, as it does in production.
            Future<?> relaying =
                    threads.submit(
                            () -> {
                                while (writing.get()) {
                                    relay.publishAll();
                                }
                            });
            start.countDown();
            for (Future<?> writer : written) {
                writer.get();
            }
            writing.set(false);
            relaying.get();
        }
        relay.publishAll();

        int total = 0;
        for (String payment : payments) {
            total += assertInVersionOrder(records("payments", payment), payment);
        }
        for (String ledger : ledgers) {
            total += assertInVersionOrder(records("ledger.entries", ledger), ledger);
        }
        assertThat(total).isEqualTo(writers * transactionsEach * 3);
    }

    @Test
    void aRowCommittedAfterLaterRowsWerePublishedIsStillPublished() throws Exception {
        String late = id("pay");
        String early = id("pay");
        CountDownLatch appended = new CountDownLatch(1);
        CompletableFuture<Void> commit = new CompletableFuture<>();
        // The late row takes its id first, then commits only after a later id is published.
        CompletableFuture<Void> slow =
                CompletableFuture.runAsync(
                        () ->
                                transactions.executeWithoutResult(
                                        status -> {
                                            outbox.append(event("payments", late));
                                            appended.countDown();
                                            commit.join();
                                        }));
        appended.await();
        transactions.executeWithoutResult(status -> outbox.append(event("payments", early)));
        relay.publishAll();
        assertThat(records("payments", early)).hasSize(1);
        assertThat(records("payments", late)).isEmpty();

        commit.complete(null);
        slow.get();
        relay.publishAll();

        assertThat(records("payments", late)).hasSize(1);
    }

    /** Asserts the key's records carry versions 1, 2, 3 and so on, in order: how many there are. */
    private static int assertInVersionOrder(List<ConsumerRecord<String, String>> records, String key) {
        List<Long> versions =
                records.stream().map(r -> JSON.readTree(r.value()).get("aggregate_version").asLong()).toList();
        assertThat(versions).as("versions of " + key).isNotEmpty();
        for (int i = 0; i < versions.size(); i++) {
            assertThat(versions.get(i)).as("versions of " + key + ": " + versions).isEqualTo(i + 1L);
        }
        return versions.size();
    }

    private static List<ConsumerRecord<String, String>> records(String topic, String key) {
        return PlumbKafka.records(topic).stream().filter(r -> key.equals(r.key())).toList();
    }

    private static String id(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    private static NewEvent event(String topic, String aggregateId) {
        return new NewEvent(
                UUID.randomUUID(),
                topic,
                "test.happened",
                1,
                topic.equals("payments") ? "payment" : "ledger",
                aggregateId,
                Map.of("subject", aggregateId, "amount", 100));
    }
}
