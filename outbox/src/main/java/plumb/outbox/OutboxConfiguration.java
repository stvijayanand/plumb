package plumb.outbox;

import java.time.Clock;
import org.flywaydb.core.Flyway;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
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
 * but their own history table, {@code outbox_schema_history}, after the application's own
 * migrations have run.
 */
@Configuration(proxyBeanMethods = false)
public class OutboxConfiguration {

    /** The outbox's Flyway history table, beside the application's. */
    static final String HISTORY_TABLE = "outbox_schema_history";

    @Bean
    OutboxMigrations outboxMigrations(Flyway flyway, FlywayMigrationInitializer applicationMigrations) {
        // Taking the application's initializer makes its migrations run first.
        Flyway outbox =
                Flyway.configure()
                        .configuration(flyway.getConfiguration())
                        .locations("classpath:db/outbox")
                        .table(HISTORY_TABLE)
                        // Not the application's target: that names its own versions.
                        .target("latest")
                        // The schema already holds the application's tables.
                        .baselineOnMigrate(true)
                        .baselineVersion("0")
                        .load();
        outbox.migrate();
        return new OutboxMigrations();
    }

    @Bean
    Outbox outbox(JdbcClient jdbc, Clock clock, OutboxMigrations migrated) {
        JsonMapper json =
                JsonMapper.builder()
                        .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                        .build();
        return new Outbox(jdbc, clock, json);
    }

    /** Marks the outbox's migrations as run, so nothing uses the outbox before they have. */
    static final class OutboxMigrations {}
}
