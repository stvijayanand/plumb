package plumb.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import plumb.testsupport.PlumbKafka;
import plumb.testsupport.PlumbPostgres;
import tools.jackson.databind.json.JsonMapper;

/**
 * One active outbox relay at a time (ADR 0009, #128; failure-mode row 35): two relays run against
 * the same outbox, as in two orchestrator instances, and only the one holding the advisory lock
 * publishes; when its lock connection is killed, the other takes over. Each test builds its own two
 * relays and closes them, so no relay of a Spring context holds the lock meanwhile.
 */
@SpringBootTest(
        classes = OutboxRelayLockTest.TestApplication.class,
        properties = {"plumb.outbox.relay.topics=payments,ledger.entries", "plumb.outbox.relay.batch-size=5"})
class OutboxRelayLockTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(OutboxConfiguration.class)
    @EnableConfigurationProperties(OutboxRelayProperties.class)
    static class TestApplication {

        @Bean
        Clock clock() {
            return Clock.fixed(Instant.parse("2027-01-04T09:30:00Z"), ZoneOffset.UTC);
        }
    }

    @DynamicPropertySource
    static void dependencies(DynamicPropertyRegistry registry) {
        PlumbPostgres.registerProperties(registry);
        PlumbKafka.registerProperties(registry);
    }

    @Autowired Outbox outbox;
    @Autowired OutboxRelayProperties properties;
    @Autowired TransactionTemplate transactions;

    @Test
    void ofTwoRelaysOnlyTheOneHoldingTheLockPublishes() throws Exception {
        List<String> keys = List.of(id("pay"), id("pay"), id("pay"));
        try (OutboxRelay active = relay();
                OutboxRelay standby = relay()) {
            transactions.executeWithoutResult(status -> outbox.append(event(keys.getFirst())));
            assertThat(active.publishAll()).isPositive();

            Relaying relaying = new Relaying(active, standby);
            write(keys, 8, 6, () -> {});
            relaying.stop();

            assertThat(relaying.standbyPublished).as("published by the standby").isZero();
            active.publishAll();
            transactions.executeWithoutResult(status -> outbox.append(event(keys.getFirst())));
            assertThat(standby.publishAll()).isZero();
            assertThat(active.publishAll()).isEqualTo(1);
            assertThat(total(keys)).isEqualTo(1 + 8 * 6 * 2 + 1);
        }
    }

    /**
     * The active relay's lock connection is killed while both relays poll and writers write. The
     * active relay stops polling just before, so it does not take the lock back at once, but its
     * last run may still be in flight: the standby must take over without overlapping it.
     */
    @Test
    void whenTheActiveRelaysConnectionIsKilledTheStandbyPublishesTheRestInOrder() throws Exception {
        List<String> keys = List.of(id("pay"), id("pay"), id("pay"));
        try (OutboxRelay active = relay();
                OutboxRelay standby = relay()) {
            transactions.executeWithoutResult(status -> outbox.append(event(keys.getFirst())));
            assertThat(active.publishAll()).isPositive();

            Relaying relaying = new Relaying(active, standby);
            write(
                    keys,
                    8,
                    6,
                    () -> {
                        relaying.stopActive();
                        assertThat(killActiveRelaysLockConnection()).isTrue();
                    });
            relaying.stop();
            int afterwards = standby.publishAll();

            assertThat(relaying.standbyPublished + afterwards).as("published by the standby").isPositive();
            transactions.executeWithoutResult(status -> outbox.append(event(keys.getFirst())));
            assertThat(active.publishAll()).as("published by the old active relay").isZero();
            assertThat(standby.publishAll()).isEqualTo(1);
            assertThat(total(keys)).isEqualTo(1 + 8 * 6 * 2 + 1);
        }
    }

    /**
     * The active relay's lock connection is killed while one of its batches is sent but not yet
     * marked. The standby takes the lock at once, but waits for that batch to end before it selects
     * any row: otherwise {@code SKIP LOCKED} would let it send the key's later events first.
     */
    @Test
    void aStandbyThatTakesOverWaitsForTheOldHoldersBatchInFlight() throws Exception {
        String key = id("pay");
        CountDownLatch sent = new CountDownLatch(1);
        CountDownLatch mark = new CountDownLatch(1);
        try (OutboxRelay active = relay();
                OutboxRelay standby = relay();
                ExecutorService threads = Executors.newFixedThreadPool(2)) {
            active.publishAll();
            for (int i = 0; i < 12; i++) {
                transactions.executeWithoutResult(status -> outbox.append(event(key)));
            }
            active.beforeMarking(
                    () -> {
                        sent.countDown();
                        try {
                            mark.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                    });
            Future<Integer> activeRun = threads.submit(active::publishAll);
            Future<Integer> standbyRun;
            // A failure lets the held batch go on, so the executor can close.
            try {
                assertThat(sent.await(30, TimeUnit.SECONDS)).as("the active relay's batch sent").isTrue();
                assertThat(killActiveRelaysLockConnection()).isTrue();

                standbyRun = threads.submit(standby::publishAll);
                Thread.sleep(500);
                assertThat(standbyRun).as("the standby, while the old holder's batch is open").isNotDone();
            } finally {
                mark.countDown();
            }
            assertThat(activeRun.get(30, TimeUnit.SECONDS)).as("published by the old active relay").isEqualTo(5);
            assertThat(standbyRun.get(30, TimeUnit.SECONDS)).as("published by the standby").isEqualTo(7);
        }
        assertThat(total(List.of(key))).isEqualTo(12);
    }

    // --- Helpers -------------------------------------------------------------------------------

    /**
     * Ends the session that holds the relay's advisory lock, as the database's superuser: what a
     * crashed process or a lost network does to the active relay. Whether there was one.
     */
    private static boolean killActiveRelaysLockConnection() {
        try (Connection connection =
                        DriverManager.getConnection(
                                PlumbPostgres.jdbcUrl(), PlumbPostgres.SUPERUSER, PlumbPostgres.SUPERUSER_PASSWORD);
                PreparedStatement statement =
                        connection.prepareStatement(
                                """
                                SELECT pg_terminate_backend(a.pid, 10000)
                                FROM pg_stat_activity a JOIN pg_locks l ON l.pid = a.pid
                                WHERE a.application_name = ? AND l.locktype = 'advisory' AND l.granted
                                  AND l.classid::bigint = ? AND l.objid::bigint = ? AND l.objsubid = 1
                                """)) {
            statement.setString(1, OutboxRelay.LOCK_CONNECTION_NAME);
            statement.setLong(2, OutboxRelay.LOCK_KEY >>> 32);
            statement.setLong(3, OutboxRelay.LOCK_KEY & 0xFFFF_FFFFL);
            try (ResultSet killed = statement.executeQuery()) {
                return killed.next() && killed.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private OutboxRelay relay() {
        return new OutboxRelay(properties, Clock.systemUTC());
    }

    /** Both relays polling in a loop of their own, as two instances' schedules would. */
    private static final class Relaying {

        final AtomicBoolean activePolling = new AtomicBoolean(true);
        final AtomicBoolean standbyPolling = new AtomicBoolean(true);
        final ExecutorService threads = Executors.newFixedThreadPool(2);
        final Future<Integer> active;
        final Future<Integer> standby;
        int standbyPublished;

        Relaying(OutboxRelay active, OutboxRelay standby) {
            this.active = threads.submit(() -> poll(active, activePolling));
            this.standby = threads.submit(() -> poll(standby, standbyPolling));
        }

        private static int poll(OutboxRelay relay, AtomicBoolean polling) {
            int published = 0;
            while (polling.get()) {
                published += relay.publishAll();
            }
            return published;
        }

        /** Stops the active relay's loop after its current run, which may still be in flight. */
        void stopActive() {
            activePolling.set(false);
        }

        void stop() throws Exception {
            activePolling.set(false);
            standbyPolling.set(false);
            active.get();
            standbyPublished = standby.get();
            threads.close();
        }
    }

    /**
     * Writes from several threads at once, each transaction appending two events for one of the
     * keys; {@code halfway} runs once half the transactions have committed.
     */
    private void write(List<String> keys, int writers, int transactionsEach, Runnable halfway) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch half = new CountDownLatch(writers * transactionsEach / 2);
        try (ExecutorService threads = Executors.newFixedThreadPool(writers)) {
            List<Future<?>> written = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                written.add(
                        threads.submit(
                                () -> {
                                    start.await();
                                    for (int t = 0; t < transactionsEach; t++) {
                                        String key = keys.get(ThreadLocalRandom.current().nextInt(keys.size()));
                                        transactions.executeWithoutResult(
                                                status -> outbox.append(List.of(event(key), event(key))));
                                        half.countDown();
                                    }
                                    return null;
                                }));
            }
            start.countDown();
            half.await();
            halfway.run();
            for (Future<?> writer : written) {
                writer.get();
            }
        }
    }

    /** Asserts each key's records carry versions 1, 2, 3 and so on, in order: how many in all. */
    private static int total(List<String> keys) {
        int total = 0;
        for (String key : keys) {
            List<Long> versions =
                    PlumbKafka.records("payments").stream()
                            .filter(r -> key.equals(r.key()))
                            .map(ConsumerRecord::value)
                            .map(v -> JSON.readTree(v).get("aggregate_version").asLong())
                            .toList();
            for (int i = 0; i < versions.size(); i++) {
                assertThat(versions.get(i)).as("versions of " + key + ": " + versions).isEqualTo(i + 1L);
            }
            total += versions.size();
        }
        return total;
    }

    private static String id(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    private static NewEvent event(String paymentId) {
        return new NewEvent(
                UUID.randomUUID(),
                "payments",
                "test.happened",
                1,
                "payment",
                paymentId,
                Map.of("subject", paymentId, "amount", 100));
    }
}
