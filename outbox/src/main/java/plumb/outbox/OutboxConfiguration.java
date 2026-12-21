package plumb.outbox;

import java.time.Clock;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wires the outbox into a Spring application: import this configuration and inject {@link
 * Outbox}. The application supplies the data source, its transaction manager, Flyway and a {@link
 * Clock} bean: the simulated clock (ADR 0015), or a fixed one in tests.
 *
 * <p>The outbox's migrations, under {@code db/outbox}, run with the application's Flyway settings
 * but their own history table, {@code outbox_schema_history}, <b>before</b> the application's own
 * migrations: each module that the application imports migrates first (the ledger, then the
 * outbox), and the application's own Flyway runs last (#93).
 */
@Configuration(proxyBeanMethods = false)
public class OutboxConfiguration {

    /** The outbox's Flyway history table, beside the application's. */
    static final String HISTORY_TABLE = "outbox_schema_history";

    /**
     * The name of the bean that runs the outbox's migrations, so a module whose migrations must run
     * before the outbox's can depend on it.
     */
    public static final String MIGRATIONS_BEAN = "outboxMigrations";

    @Bean(MIGRATIONS_BEAN)
    OutboxMigrations outboxMigrations(Flyway flyway) {
        ModuleMigrations.migrate(flyway, "classpath:db/outbox", HISTORY_TABLE);
        return new OutboxMigrations();
    }

    /** Makes the application's own migrations run after the outbox's. */
    @Bean
    static BeanFactoryPostProcessor outboxMigratesBeforeTheApplication() {
        return ModuleMigrations.runBefore(MIGRATIONS_BEAN);
    }

    @Bean
    Outbox outbox(JdbcClient jdbc, Clock clock, OutboxMigrations migrated) {
        JsonMapper json =
                JsonMapper.builder()
                        .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                        .build();
        return new Outbox(jdbc, clock, json, EventSchemas.load());
    }

    /** Marks the outbox's migrations as run, so nothing uses the outbox before they have. */
    static final class OutboxMigrations {}
}
