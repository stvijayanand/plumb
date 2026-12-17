package plumb.ledger;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import plumb.outbox.Outbox;
import plumb.outbox.OutboxConfiguration;

/**
 * Wires the ledger into a Spring application: import this configuration and inject {@link Ledger}.
 * The application supplies the data source, its transaction manager, Flyway, which runs the
 * ledger's migrations from {@code db/migration}, and the {@link java.time.Clock} the outbox stamps
 * events with. It imports the outbox, which the ledger writes its {@code ledger.entries} events to.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LedgerProperties.class)
@Import(OutboxConfiguration.class)
public class LedgerConfiguration {

    @Bean
    Ledger ledger(JdbcClient jdbc, LedgerProperties properties, Outbox outbox) {
        return new Ledger(new Journal(jdbc), properties, outbox);
    }
}
