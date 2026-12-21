package plumb.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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

/**
 * The purge of published outbox rows (ADR 0009, #129), on the wall clock: it runs here at a time
 * the test gives, with a purge age of 3 days rather than the default 7, so the age is shown to be
 * a setting, and batches of 2, so a purge of more rows than a batch is shown to take them all.
 * Rows are published by the relay itself, which marks them on the real wall clock.
 * The context is closed after the class, so its relay lets go of the advisory lock (#128) for the
 * next class's relays.
 */
@DirtiesContext
@SpringBootTest(
        classes = OutboxPurgeTest.TestApplication.class,
        properties = {
            "plumb.outbox.relay.topics=payments",
            "plumb.outbox.purge.age=3d",
            "plumb.outbox.purge.batch-size=2"
        })
class OutboxPurgeTest {

    static final Duration PURGE_AGE = Duration.ofDays(3);

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(OutboxRelayConfiguration.class)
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
    @Autowired OutboxRelay relay;
    @Autowired OutboxPurge purge;
    @Autowired TransactionTemplate transactions;

    @Test
    void onlyRowsPublishedLongerAgoThanThePurgeAgeArePurged() {
        List<String> published = List.of(id(), id(), id(), id(), id());
        Instant before = Instant.now();
        published.forEach(this::append);
        relay.publishAll();
        Instant after = Instant.now();
        String unpublished = id();
        append(unpublished);

        // Published less than the purge age before: kept.
        purge.purge(before.plus(PURGE_AGE).minusSeconds(60));
        assertThat(published).allSatisfy(p -> assertThat(outbox.events("payment", p)).hasSize(1));

        // Published longer ago than the purge age: purged, across batches. Unpublished: kept.
        purge.purge(after.plus(PURGE_AGE).plusSeconds(60));
        assertThat(published).allSatisfy(p -> assertThat(outbox.events("payment", p)).isEmpty());
        assertThat(outbox.events("payment", unpublished)).hasSize(1);
    }

    private void append(String paymentId) {
        transactions.executeWithoutResult(
                status ->
                        outbox.append(
                                new NewEvent(
                                        UUID.randomUUID(),
                                        "payments",
                                        "test.happened",
                                        1,
                                        "payment",
                                        paymentId,
                                        Map.of("subject", paymentId, "amount", 100))));
    }

    private static String id() {
        return "pay-" + UUID.randomUUID();
    }
}
