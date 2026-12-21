package plumb.orchestrator;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;
import plumb.ledger.LedgerConfiguration;
import plumb.outbox.OutboxRelayConfiguration;

/**
 * The payment orchestrator (design doc component 1). It shares the {@code plumb} database with the
 * ledger, which it imports as a library, so a ledger entry, the payment change that caused it and
 * their outbox rows commit in one transaction. It also runs the outbox relay (ADR 0009, #125) as one
 * more worker, which publishes those rows to Kafka.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
@Import({LedgerConfiguration.class, OutboxRelayConfiguration.class})
public class OrchestratorApplication {

    public static void main(String[] args) {
        SpringApplication.run(OrchestratorApplication.class, args);
    }
}
