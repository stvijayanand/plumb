package plumb.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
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
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;
import plumb.testsupport.PlumbPostgres;

/**
 * The outbox as a module that writes events sees it: a Spring application that imports {@link
 * OutboxConfiguration} and supplies the clock, against the shared Postgres container.
 */
@SpringBootTest(classes = OutboxTest.TestApplication.class)
class OutboxTest {

    /** The simulated clock's time in every test: it stands still (ADR 0015). */
    static final Instant NOW = Instant.parse("2027-01-04T09:30:00Z");

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(OutboxConfiguration.class)
    static class TestApplication {

        @Bean
        Clock clock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        PlumbPostgres.registerProperties(registry);
    }

    @Autowired Outbox outbox;
    @Autowired TransactionTemplate transactions;
    @Autowired JdbcTemplate jdbc;

    @Test
    void anAppendedEventCarriesTheEnvelopeAndThePayload() {
        UUID eventId = UUID.randomUUID();
        String paymentId = "pay-" + UUID.randomUUID();

        transactions.executeWithoutResult(
                status ->
                        outbox.append(
                                new NewEvent(
                                        eventId,
                                        "payments",
                                        "test.happened",
                                        1,
                                        "payment",
                                        paymentId,
                                        Map.of("amount", 12_500, "subject", "card"))));

        OutboxEvent event = outbox.event(eventId).orElseThrow();
        assertThat(event.eventId()).isEqualTo(eventId);
        assertThat(event.topic()).isEqualTo("payments");
        assertThat(event.type()).isEqualTo("test.happened");
        assertThat(event.schemaVersion()).isEqualTo(1);
        assertThat(event.aggregateType()).isEqualTo("payment");
        assertThat(event.aggregateId()).isEqualTo(paymentId);
        assertThat(event.key()).isEqualTo(paymentId);
        assertThat(event.aggregateVersion()).isEqualTo(1);
        assertThat(event.occurredAt()).isEqualTo(NOW);
        assertThat(event.traceparent()).isEmpty();
        assertThat(event.payload().get("amount").asLong()).isEqualTo(12_500);
        assertThat(event.payload().get("subject").asString()).isEqualTo("card");
    }

    @Test
    void eachAggregatesVersionsCountUpFromOneOnTheirOwn() {
        String first = "pay-" + UUID.randomUUID();
        String second = "pay-" + UUID.randomUUID();

        transactions.executeWithoutResult(
                status -> outbox.append(List.of(event(first), event(second), event(first))));
        transactions.executeWithoutResult(status -> outbox.append(event(first)));

        assertThat(outbox.events("payment", first))
                .extracting(OutboxEvent::aggregateVersion)
                .containsExactly(1L, 2L, 3L);
        assertThat(outbox.events("payment", second))
                .extracting(OutboxEvent::aggregateVersion)
                .containsExactly(1L);
    }

    @Test
    void anAggregatesEventsAreReadInTheOrderTheyWereAppended() {
        String paymentId = "pay-" + UUID.randomUUID();
        NewEvent created = event(paymentId);
        NewEvent authorized = event(paymentId);

        transactions.executeWithoutResult(status -> outbox.append(List.of(created, authorized)));

        assertThat(outbox.events("payment", paymentId))
                .extracting(OutboxEvent::eventId)
                .containsExactly(created.eventId(), authorized.eventId());
    }

    @Test
    void appendingNeedsTheCallersTransaction() {
        NewEvent event = event("pay-" + UUID.randomUUID());

        assertThatThrownBy(() -> outbox.append(event))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(outbox.event(event.eventId())).isEmpty();
    }

    @Test
    void anEventRollsBackWithItsTransactionAndUsesUpNoVersion() {
        String paymentId = "pay-" + UUID.randomUUID();
        NewEvent rolledBack = event(paymentId);

        transactions.executeWithoutResult(
                status -> {
                    outbox.append(rolledBack);
                    status.setRollbackOnly();
                });
        transactions.executeWithoutResult(status -> outbox.append(event(paymentId)));

        assertThat(outbox.event(rolledBack.eventId())).isEmpty();
        assertThat(outbox.events("payment", paymentId))
                .extracting(OutboxEvent::aggregateVersion)
                .containsExactly(1L);
    }

    @Test
    void anEventIdIsAppendedOnlyOnce() {
        NewEvent event = event("pay-" + UUID.randomUUID());
        transactions.executeWithoutResult(status -> outbox.append(event));

        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> outbox.append(event)))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void theOutboxMigrationsHaveTheirOwnHistoryTableOwnedByTheMigrationRole() {
        assertThat(
                        jdbc.queryForObject(
                                "SELECT tableowner FROM pg_tables WHERE schemaname = ? AND tablename = ?",
                                String.class,
                                PlumbPostgres.SCHEMA,
                                OutboxConfiguration.HISTORY_TABLE))
                .isEqualTo(PlumbPostgres.MIGRATOR_USER);
    }

    @Test
    void aPayloadThatBreaksItsSchemaThrowsAndRollsBackTheCallersTransaction() {
        String paymentId = "pay-" + UUID.randomUUID();
        NewEvent valid = event(paymentId);
        NewEvent invalid = event(paymentId, Map.of("subject", 42));

        assertThatThrownBy(
                        () ->
                                transactions.executeWithoutResult(
                                        status -> {
                                            outbox.append(valid);
                                            outbox.append(invalid);
                                        }))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("test.happened")
                .hasMessageContaining("amount")
                .hasMessageContaining("subject");
        assertThat(outbox.event(valid.eventId())).isEmpty();
        assertThat(outbox.event(invalid.eventId())).isEmpty();
    }

    @Test
    void anEventWhoseTypeOrSchemaVersionHasNoSchemaIsRejected() {
        String paymentId = "pay-" + UUID.randomUUID();
        Map<String, Object> payload = Map.of("subject", paymentId, "amount", 100);
        NewEvent unknownType =
                new NewEvent(UUID.randomUUID(), "payments", "test.unheard_of", 1, "payment", paymentId, payload);
        NewEvent unknownVersion =
                new NewEvent(UUID.randomUUID(), "payments", "test.happened", 2, "payment", paymentId, payload);

        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> outbox.append(unknownType)))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("test.unheard_of v1");
        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> outbox.append(unknownVersion)))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("test.happened v2");
        assertThat(outbox.events("payment", paymentId)).isEmpty();
    }

    private static NewEvent event(String paymentId) {
        return event(paymentId, Map.of("subject", paymentId, "amount", 100));
    }

    private static NewEvent event(String paymentId, Map<String, Object> payload) {
        return new NewEvent(
                UUID.randomUUID(), "payments", "test.happened", 1, "payment", paymentId, payload);
    }
}
