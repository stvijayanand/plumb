package plumb.orchestrator;

import java.time.Clock;
import java.time.ZoneOffset;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;
import plumb.ledger.LedgerConfiguration;

/**
 * The payment orchestrator (design doc component 1). It shares the {@code plumb} database with the
 * ledger, which it imports as a library, so a ledger entry, the payment change that caused it and
 * their outbox rows commit in one transaction.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
@Import(LedgerConfiguration.class)
public class OrchestratorApplication {

    public static void main(String[] args) {
        SpringApplication.run(OrchestratorApplication.class, args);
    }

    /**
     * The simulated clock (ADR 0015), standing still at its start until the clock work lets it
     * advance. The outbox stamps events with it, and nothing here reads the system clock for
     * business time.
     */
    @Bean
    Clock simulatedClock(OrchestratorProperties properties) {
        return Clock.fixed(properties.clockStart(), ZoneOffset.UTC);
    }
}
