package plumb.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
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
 * The relay lag metric (ADR 0009, #129), as an application's {@link MeterRegistry} exports it: the
 * age of the oldest unpublished outbox row, in seconds. Scheduling is off, so rows pile up
 * unpublished, as they do while Kafka is down, until the test runs the relay.
 * The context is closed after the class, so its relay lets go of the advisory lock (#128) for the
 * next class's relays.
 */
@DirtiesContext
@SpringBootTest(
        classes = OutboxLagTest.TestApplication.class,
        properties = "plumb.outbox.relay.topics=payments")
class OutboxLagTest {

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
    @Autowired MeterRegistry meters;
    @Autowired TransactionTemplate transactions;

    @Test
    void theOldestUnpublishedRowsAgeRisesUntilTheRelayCatchesUpThenIsZero() throws Exception {
        relay.publishAll();
        assertThat(lag().value()).isZero();

        append();
        Thread.sleep(300);
        double first = lag().value();
        append();
        Thread.sleep(300);
        double second = lag().value();
        assertThat(first).isGreaterThanOrEqualTo(0.3);
        // The oldest row sets it, not the newest.
        assertThat(second).isGreaterThanOrEqualTo(first + 0.3);

        relay.publishAll();
        assertThat(lag().value()).isZero();
    }

    @Test
    void theLagIsInSeconds() {
        assertThat(lag().getId().getBaseUnit()).isEqualTo("seconds");
    }

    private Gauge lag() {
        return meters.get("outbox.oldest_unpublished_age").gauge();
    }

    private void append() {
        String paymentId = "pay-" + UUID.randomUUID();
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
}
