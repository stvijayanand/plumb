package plumb.ledger;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import plumb.outbox.Outbox;
import plumb.outbox.OutboxEvent;
import plumb.testsupport.PlumbPostgres;

/**
 * The ledger module as a caller sees it: a Spring application that imports {@link
 * LedgerConfiguration}, against the shared Postgres container. Tests call only the {@link Ledger}
 * interface, each inside its own transaction, as the ledger's callers do.
 */
@SpringBootTest(
        classes = LedgerTestBase.TestApplication.class,
        properties =
                "plumb.ledger.authorization-grace-period="
                        + LedgerTestBase.AUTHORIZATION_GRACE_PERIOD)
abstract class LedgerTestBase {

    /** The grace period every ledger test runs with. */
    static final String AUTHORIZATION_GRACE_PERIOD = "PT30M";

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(LedgerConfiguration.class)
    static class TestApplication {

        /** The simulated clock, standing still (ADR 0015): what the outbox stamps events with. */
        @Bean
        Clock clock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    /** The simulated clock's time in every ledger test. */
    static final Instant NOW = Instant.parse("2026-12-16T09:00:00Z");

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        PlumbPostgres.registerProperties(registry);
    }

    @Autowired Ledger ledger;
    @Autowired TransactionTemplate transactions;
    @Autowired Outbox outbox;

    /** Runs the work in a transaction of its own, which commits unless the work throws. */
    <T> T inTransaction(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    void inTransaction(Runnable work) {
        transactions.executeWithoutResult(status -> work.run());
    }

    /** A merchant no other test uses, so tests sharing the database don't see each other. */
    static String newMerchantId() {
        return "merchant-" + UUID.randomUUID();
    }

    /** A merchant whose accounts are open. */
    String openMerchant() {
        String merchantId = newMerchantId();
        inTransaction(() -> ledger.openMerchantAccounts(merchantId));
        return merchantId;
    }

    /** The merchant's {@code ledger.entries} events, oldest first. */
    List<OutboxEvent> events(String merchantId) {
        return outbox.events(EntryEvents.AGGREGATE_TYPE, merchantId);
    }

    static String newPaymentId() {
        return "pay-" + UUID.randomUUID();
    }
}
