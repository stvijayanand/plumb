package plumb.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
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
import org.testcontainers.kafka.KafkaContainer;
import plumb.testsupport.PlumbKafka;
import plumb.testsupport.PlumbPostgres;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The outbox relay loses no event when Kafka or the relay itself fails (ADR 0009, #127; rows 33 and
 * 34 of the design doc's failure table). It runs against a Kafka of its own, never the shared one,
 * because it pauses it; scheduling is off, so a relay runs only when a test runs it.
 */
@SpringBootTest(
        classes = OutboxRelayFailureTest.TestApplication.class,
        properties = {"plumb.outbox.relay.topics=payments,ledger.entries", "plumb.outbox.relay.send-timeout=3s"})
@DirtiesContext
class OutboxRelayFailureTest {

    static final Instant NOW = Instant.parse("2027-01-04T09:30:00Z");

    static final JsonMapper JSON = JsonMapper.builder().build();

    /** Paused by a test, so not {@link PlumbKafka}'s container, which other test classes share. */
    static final KafkaContainer KAFKA = startKafka();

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
        registry.add("plumb.outbox.relay.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @AfterAll
    static void stopKafka() {
        KAFKA.stop();
    }

    @Autowired Outbox outbox;
    @Autowired OutboxRelayProperties properties;
    @Autowired TransactionTemplate transactions;
    @Autowired MeterRegistry meters;

    /** The relay lag gauge, {@value OutboxLag#METRIC}, in seconds (#129). */
    private double lag() {
        return meters.get(OutboxLag.METRIC).gauge().value();
    }

    /** Sends what earlier tests left unpublished, so each test's relay starts on its own rows. */
    @BeforeEach
    void drainTheOutbox() {
        try (OutboxRelay relay = newRelay()) {
            relay.publishAll();
        }
    }

    @Test
    void whileKafkaIsDownEventsCommitAndOnceItIsBackEveryOneArrivesInEachKeysVersionOrder()
            throws Exception {
        List<String> payments = List.of(id("pay"), id("pay"), id("pay"));
        String ledger = id("merchant");
        Set<UUID> written = ConcurrentHashMap.newKeySet();
        AtomicInteger committed = new AtomicInteger();
        AtomicInteger failedRuns = new AtomicInteger();
        AtomicLong longestRunNanos = new AtomicLong();
        AtomicBoolean writing = new AtomicBoolean(true);
        AtomicBoolean relaying = new AtomicBoolean(true);
        try (OutboxRelay relay = newRelay();
                ExecutorService threads = Executors.newFixedThreadPool(3)) {
            // A failure stops the writers and the poller, so the executor can close.
            try {
                // Payments keep committing throughout, before, during and after the outage.
                List<Future<?>> writers = new ArrayList<>();
                for (int w = 0; w < 2; w++) {
                    writers.add(
                            threads.submit(
                                    () -> {
                                        while (writing.get()) {
                                            String payment =
                                                    payments.get(ThreadLocalRandom.current().nextInt(payments.size()));
                                            List<NewEvent> events =
                                                    List.of(event("payments", payment), event("ledger.entries", ledger));
                                            transactions.executeWithoutResult(status -> outbox.append(events));
                                            events.forEach(e -> written.add(e.eventId()));
                                            committed.incrementAndGet();
                                            Thread.sleep(20);
                                        }
                                        return null;
                                    }));
                }
                // The relay polls throughout, as its schedule does; a failed run is retried.
                Future<?> polling =
                        threads.submit(
                                () -> {
                                    while (relaying.get()) {
                                        long started = System.nanoTime();
                                        try {
                                            relay.publishAll();
                                        } catch (OutboxRelayException e) {
                                            failedRuns.incrementAndGet();
                                        }
                                        longestRunNanos.accumulateAndGet(System.nanoTime() - started, Math::max);
                                        Thread.sleep(100);
                                    }
                                    return null;
                                });

                await(() -> committed.get() >= 10, "writes before the outage");
                KAFKA.getDockerClient().pauseContainerCmd(KAFKA.getContainerId()).exec();
                int committedWhenDown;
                try {
                    committedWhenDown = committed.get();
                    await(() -> failedRuns.get() >= 2, "relay runs failing while Kafka is down");
                    // The rows wait in Postgres, and the relay lag shows it (#129).
                    double lagWhenDown = lag();
                    await(() -> lag() >= lagWhenDown + 1, "the relay lag rising while Kafka is down");
                    assertThat(committed.get())
                            .as("transactions committed while Kafka was down")
                            .isGreaterThan(committedWhenDown);
                } finally {
                    KAFKA.getDockerClient().unpauseContainerCmd(KAFKA.getContainerId()).exec();
                }
                int committedWhenBack = committed.get();
                await(() -> committed.get() >= committedWhenBack + 10, "writes after the outage");
                writing.set(false);
                for (Future<?> writer : writers) {
                    writer.get();
                }
                relaying.set(false);
                polling.get();
                await(
                        () -> {
                            try {
                                relay.publishAll();
                                return true;
                            } catch (OutboxRelayException e) {
                                return false;
                            }
                        },
                        "the relay catching up");
            } finally {
                writing.set(false);
                relaying.set(false);
            }
        }

        assertThat(lag()).as("the relay lag once the relay caught up").isZero();
        // A failed run gave up within its send timeout rather than hang (ADR 0009, #127).
        assertThat(Duration.ofNanos(longestRunNanos.get())).isLessThan(properties.sendTimeout().multipliedBy(3));
        // At least once: a send Kafka took in just before it paused may arrive twice. A consumer's
        // inbox drops the second copy, and what remains is every event, in each key's version order.
        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        records.addAll(records("payments", Set.copyOf(payments)));
        records.addAll(records("ledger.entries", Set.of(ledger)));
        Map<String, JsonNode> firstCopies = new LinkedHashMap<>();
        records.forEach(r -> firstCopies.putIfAbsent(eventId(r), JSON.readTree(r.value())));
        assertThat(firstCopies.keySet())
                .containsExactlyInAnyOrderElementsOf(written.stream().map(UUID::toString).toList());
        for (String key : concat(payments, ledger)) {
            List<Long> versions =
                    firstCopies.values().stream()
                            .filter(e -> e.get("aggregate_id").asString().equals(key))
                            .map(e -> e.get("aggregate_version").asLong())
                            .toList();
            assertThat(versions).as("versions of " + key).isNotEmpty();
            for (int i = 0; i < versions.size(); i++) {
                assertThat(versions.get(i)).as("versions of " + key + ": " + versions).isEqualTo(i + 1L);
            }
        }
    }

    @Test
    void aRelayStoppedAfterSendingAndBeforeMarkingIsFollowedByOneThatSendsTheSameEventIdsAgain() {
        List<String> payments = List.of(id("pay"), id("pay"));
        List<String> written = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            for (String payment : payments) {
                NewEvent event = event("payments", payment);
                transactions.executeWithoutResult(status -> outbox.append(event));
                written.add(event.eventId().toString());
            }
        }

        try (OutboxRelay stopped = newRelay()) {
            stopped.beforeMarking(
                    () -> {
                        throw new IllegalStateException("relay stopped after sending, before marking");
                    });
            assertThatThrownBy(stopped::publishAll).hasMessageContaining("before marking");
        }
        assertThat(records("payments", Set.copyOf(payments)).stream().map(OutboxRelayFailureTest::eventId))
                .as("sent by the stopped relay")
                .containsExactlyInAnyOrderElementsOf(written);

        try (OutboxRelay next = newRelay()) {
            next.publishAll();
        }

        List<String> eventIds =
                records("payments", Set.copyOf(payments)).stream().map(OutboxRelayFailureTest::eventId).toList();
        List<String> twice = new ArrayList<>(written);
        twice.addAll(written);
        assertThat(eventIds).as("each event sent by both relays").containsExactlyInAnyOrderElementsOf(twice);
        // An inbox keyed on event_id keeps one copy of each, so nothing is missing or doubled.
        assertThat(Set.copyOf(eventIds)).containsExactlyInAnyOrderElementsOf(written);
    }

    private OutboxRelay newRelay() {
        return new OutboxRelay(properties, Clock.systemUTC());
    }

    private static KafkaContainer startKafka() {
        KafkaContainer container =
                new KafkaContainer(PlumbKafka.IMAGE).withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");
        container.start();
        return container;
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for " + what);
            }
            Thread.sleep(50);
        }
    }

    private static List<ConsumerRecord<String, String>> records(String topic, Set<String> keys) {
        return PlumbKafka.records(KAFKA.getBootstrapServers(), topic).stream()
                .filter(r -> keys.contains(r.key()))
                .toList();
    }

    private static String eventId(ConsumerRecord<String, String> record) {
        return JSON.readTree(record.value()).get("event_id").asString();
    }

    private static List<String> concat(List<String> keys, String key) {
        List<String> all = new ArrayList<>(keys);
        all.add(key);
        return all;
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
