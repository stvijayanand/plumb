package plumb.outbox;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The outbox relay's settings, under {@code plumb.outbox.relay} (ADR 0009, #125).
 *
 * @param bootstrapServers the Kafka cluster it publishes to
 * @param datasource the database it reads the outbox from, as its own role ({@code plumb_relay})
 * @param topics the topics it creates if they are missing, before it publishes anything; a row for
 *     any other topic is sent only if the topic exists
 * @param partitions how many partitions a topic it creates has, with the broker's default
 *     replication factor. Changing it later moves keys to other partitions, so it starts with room
 *     for consumers to scale out
 * @param batchSize how many rows one poll's transaction sends at most
 * @param pollInterval the wait between the end of one run, which publishes everything there is, and
 *     the start of the next
 * @param sendTimeout about the longest a batch waits for Kafka before its run fails and the batch is
 *     rolled back, to be sent again on a later run: while Kafka is down, rows wait in Postgres and
 *     the relay keeps trying rather than hang (#127)
 */
@ConfigurationProperties("plumb.outbox.relay")
record OutboxRelayProperties(
        String bootstrapServers,
        Database datasource,
        List<String> topics,
        @DefaultValue("6") int partitions,
        @DefaultValue("100") int batchSize,
        @DefaultValue("500ms") Duration pollInterval,
        @DefaultValue("30s") Duration sendTimeout) {

    OutboxRelayProperties {
        Objects.requireNonNull(bootstrapServers, "plumb.outbox.relay.bootstrap-servers");
        Objects.requireNonNull(datasource, "plumb.outbox.relay.datasource");
        topics = topics == null ? List.of() : List.copyOf(topics);
        if (partitions < 1 || batchSize < 1 || !pollInterval.isPositive() || !sendTimeout.isPositive()) {
            throw new IllegalArgumentException(
                    "plumb.outbox.relay: partitions, batch-size, poll-interval and send-timeout must be positive");
        }
    }

    /** A JDBC connection's settings. */
    record Database(String url, String username, String password) {

        Database {
            Objects.requireNonNull(url, "plumb.outbox.relay.datasource.url");
            Objects.requireNonNull(username, "plumb.outbox.relay.datasource.username");
        }
    }
}
