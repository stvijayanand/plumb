package plumb.ledger;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Wires the ledger into a Spring application: import this configuration and inject {@link Ledger}.
 * The application supplies the data source, its transaction manager and Flyway, which runs the
 * ledger's migrations from {@code db/migration}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LedgerProperties.class)
public class LedgerConfiguration {

    @Bean
    Ledger ledger(JdbcClient jdbc, LedgerProperties properties) {
        return new Ledger(new Journal(jdbc), properties);
    }
}
