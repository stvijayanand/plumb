package plumb.outbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The purge of published outbox rows, under {@code plumb.outbox.purge} (ADR 0009, #129). It
 * connects as the relay does, with {@code plumb.outbox.relay.datasource}.
 *
 * @param age how long a row is kept after it was published, on the wall clock: published rows
 *     serve only debugging, since backfills read the source tables
 * @param interval the wait between the end of one purge and the start of the next
 * @param batchSize how many rows one delete removes at most, so a purge never holds many row locks
 *     or one long transaction
 */
@ConfigurationProperties("plumb.outbox.purge")
record OutboxPurgeProperties(
        @DefaultValue("7d") Duration age,
        @DefaultValue("1h") Duration interval,
        @DefaultValue("1000") int batchSize) {

    OutboxPurgeProperties {
        if (!age.isPositive() || !interval.isPositive() || batchSize < 1) {
            throw new IllegalArgumentException(
                    "plumb.outbox.purge: age, interval and batch-size must be positive");
        }
    }
}
