package plumb.outbox;

import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.SchedulingConfigurer;

/**
 * Keeps the outbox small and its lag visible (ADR 0009, #129), beside the relay: {@link
 * OutboxRelayConfiguration} imports it. With scheduling enabled, {@link OutboxPurge} deletes rows
 * published longer ago than {@code plumb.outbox.purge.age} (see {@link OutboxPurgeProperties}),
 * every {@code plumb.outbox.purge.interval}, on the wall clock; a failed purge is logged and the next
 * one carries on. {@link OutboxLag} exports {@value OutboxLag#METRIC}, the age of the oldest
 * unpublished row, to the application's meter registry, if it has one.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OutboxPurgeProperties.class)
class OutboxHousekeepingConfiguration {

    private static final Logger log = LoggerFactory.getLogger(OutboxPurge.class);

    @Bean
    OutboxPurge outboxPurge(
            OutboxPurgeProperties purge,
            OutboxRelayProperties relay,
            OutboxConfiguration.OutboxMigrations migrated) {
        return new OutboxPurge(purge, relay.datasource());
    }

    @Bean
    SchedulingConfigurer outboxPurgeSchedule(OutboxPurge purge, OutboxPurgeProperties properties) {
        return registrar ->
                registrar.addFixedDelayTask(
                        () -> {
                            try {
                                int purged = purge.purge(Instant.now());
                                log.info("Purged {} outbox rows published more than {} ago", purged, properties.age());
                            } catch (RuntimeException e) {
                                log.error("Outbox purge failed; the next run carries on", e);
                            }
                        },
                        properties.interval());
    }

    @Bean
    MeterBinder outboxLag(JdbcClient jdbc, OutboxConfiguration.OutboxMigrations migrated) {
        return new OutboxLag(jdbc);
    }
}
