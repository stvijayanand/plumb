package plumb.ledger;

import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import plumb.outbox.ModuleMigrations;
import plumb.outbox.Outbox;
import plumb.outbox.OutboxConfiguration;

/**
 * Wires the ledger into a Spring application: import this configuration and inject {@link Ledger}.
 * The application supplies the data source, its transaction manager, Flyway and the {@link
 * java.time.Clock} the outbox stamps events with. It imports the outbox, which the ledger writes
 * its {@code ledger.entries} events to.
 *
 * <p>The ledger's migrations, under {@code db/ledger}, run with the application's Flyway settings
 * but their own history table, {@code ledger_schema_history}: first, before the outbox's and the
 * application's own (#93).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LedgerProperties.class)
@Import(OutboxConfiguration.class)
public class LedgerConfiguration {

    /** The ledger's Flyway history table. */
    static final String HISTORY_TABLE = "ledger_schema_history";

    static final String MIGRATIONS_BEAN = "ledgerMigrations";

    @Bean(MIGRATIONS_BEAN)
    LedgerMigrations ledgerMigrations(Flyway flyway) {
        ModuleMigrations.migrate(flyway, "classpath:db/ledger", HISTORY_TABLE);
        return new LedgerMigrations();
    }

    /** Makes the outbox's migrations, and the application's own, run after the ledger's. */
    @Bean
    static BeanFactoryPostProcessor ledgerMigratesFirst() {
        return ModuleMigrations.runBefore(MIGRATIONS_BEAN, OutboxConfiguration.MIGRATIONS_BEAN);
    }

    @Bean
    Ledger ledger(
            LedgerMigrations migrated, JdbcClient jdbc, LedgerProperties properties, Outbox outbox) {
        return new Ledger(new Journal(jdbc), properties, outbox);
    }

    /** Marks the ledger's migrations as run, so nothing uses the ledger before they have. */
    static final class LedgerMigrations {}
}
