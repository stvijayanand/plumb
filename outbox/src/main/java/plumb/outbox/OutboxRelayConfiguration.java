package plumb.outbox;

import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.SchedulingConfigurer;

/**
 * Runs the outbox relay (ADR 0009, #125) in a Spring application: import this configuration, set
 * {@code plumb.outbox.relay.*} (see {@link OutboxRelayProperties}) and enable scheduling. The relay
 * then publishes everything unpublished, waits the poll interval, and again, as one more worker of
 * the application; a failed run is logged and the next one carries on. Without scheduling it runs
 * only when {@link OutboxRelay#publishAll} is called, as in tests.
 *
 * <p>It imports {@link OutboxConfiguration}, so the outbox's migrations have run before the relay
 * reads the table. {@code published_at} is on the wall clock, never the application's {@link Clock}:
 * it is operational time, not business time.
 *
 * <p>It also imports {@link OutboxHousekeepingConfiguration}: the purge of published rows and the
 * relay lag metric (#129).
 */
@Configuration(proxyBeanMethods = false)
@Import({OutboxConfiguration.class, OutboxHousekeepingConfiguration.class})
@EnableConfigurationProperties(OutboxRelayProperties.class)
public class OutboxRelayConfiguration {

    /** Under the relay's name: its failed runs are logged here. */
    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    @Bean
    OutboxRelay outboxRelay(
            OutboxRelayProperties properties, OutboxConfiguration.OutboxMigrations migrated) {
        return new OutboxRelay(properties, Clock.systemUTC());
    }

    @Bean
    SchedulingConfigurer outboxRelaySchedule(OutboxRelay relay, OutboxRelayProperties properties) {
        return registrar ->
                registrar.addFixedDelayTask(
                        () -> {
                            try {
                                relay.publishAll();
                            } catch (RuntimeException e) {
                                log.error("Outbox relay run failed; the next run sends the batch again", e);
                            }
                        },
                        properties.pollInterval());
    }
}
