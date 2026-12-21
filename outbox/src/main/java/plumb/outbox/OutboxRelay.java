package plumb.outbox;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The outbox relay (ADR 0009, #125): copies unpublished outbox rows to Kafka, in id order, each to
 * its topic, keyed by its aggregate id, carrying the whole envelope. Each poll's transaction locks
 * up to a batch of unpublished rows ({@code FOR UPDATE SKIP LOCKED}), sends them, waits for every
 * acknowledgement and only then marks them published, on the wall clock: a failed send rolls the
 * batch back, and its rows are sent again on the next poll. It selects rows not yet published, never
 * rows past a high-water mark, so a row whose transaction commits late is still sent.
 *
 * <p>Ids for one aggregate follow commit order (see {@link Outbox}), and the producer is idempotent
 * with {@code acks=all}, so each key's events reach Kafka in version order. That holds for one relay
 * at a time: runs in this process never overlap. Delivery is at least once.
 *
 * <p>It connects to Postgres as its own role, through a small pool of its own, and creates its
 * topics, if they are missing, before it first publishes.
 */
public class OutboxRelay implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final OutboxRelayProperties properties;
    private final Clock wallClock;
    private final HikariDataSource dataSource;
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final Producer<String, String> producer;

    /** Held for each run, so two runs never overlap and break per-key order. */
    private final ReentrantLock running = new ReentrantLock();

    private volatile boolean topicsCreated;

    OutboxRelay(OutboxRelayProperties properties, Clock wallClock) {
        this.properties = properties;
        this.wallClock = wallClock;
        this.dataSource = dataSource(properties.datasource());
        this.jdbc = JdbcClient.create(dataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.producer = new KafkaProducer<>(producerConfig(properties), new StringSerializer(), new StringSerializer());
    }

    /**
     * Publishes every row that is unpublished and committed, a batch per transaction, until a batch
     * comes back short: how many it published.
     *
     * @throws RuntimeException if a send fails; that batch is rolled back and sent again next time
     */
    public int publishAll() {
        running.lock();
        try {
            createTopics();
            int total = 0;
            int published;
            do {
                published = publishBatch();
                total += published;
            } while (published == properties.batchSize());
            return total;
        } finally {
            running.unlock();
        }
    }

    private int publishBatch() {
        Integer published =
                transactions.execute(
                        status -> {
                            List<Row> rows =
                                    jdbc.sql(
                                                    """
                                                    SELECT id, event_id, topic, type, schema_version,
                                                           aggregate_type, aggregate_id, aggregate_version,
                                                           occurred_at, traceparent, payload::text AS payload
                                                    FROM outbox
                                                    WHERE published_at IS NULL
                                                    ORDER BY id
                                                    LIMIT ?
                                                    FOR UPDATE SKIP LOCKED
                                                    """)
                                            .param(properties.batchSize())
                                            .query(OutboxRelay::row)
                                            .list();
                            if (rows.isEmpty()) {
                                return 0;
                            }
                            send(rows);
                            jdbc.sql(
                                            "UPDATE outbox SET published_at = ? WHERE id IN ("
                                                    + String.join(", ", Collections.nCopies(rows.size(), "?"))
                                                    + ")")
                                    .param(OffsetDateTime.now(wallClock.withZone(ZoneOffset.UTC)))
                                    .params(rows.stream().map(Row::id).toList())
                                    .update();
                            return rows.size();
                        });
        return published == null ? 0 : published;
    }

    /** Sends the rows in order and waits for every acknowledgement. */
    private void send(List<Row> rows) {
        List<Future<RecordMetadata>> acks = new ArrayList<>();
        for (Row row : rows) {
            acks.add(producer.send(new ProducerRecord<>(row.topic(), row.aggregateId(), row.envelope())));
        }
        for (Future<RecordMetadata> ack : acks) {
            try {
                ack.get();
            } catch (ExecutionException e) {
                throw new OutboxRelayException("Kafka did not acknowledge an outbox row", e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new OutboxRelayException("Interrupted waiting for Kafka", e);
            }
        }
    }

    /** Creates the configured topics that are missing, once. */
    private void createTopics() {
        if (topicsCreated || properties.topics().isEmpty()) {
            return;
        }
        Properties config = new Properties();
        config.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, properties.bootstrapServers());
        try (Admin admin = Admin.create(config)) {
            List<NewTopic> topics =
                    properties.topics().stream()
                            .map(t -> new NewTopic(t, Optional.of(properties.partitions()), Optional.empty()))
                            .toList();
            for (var created : admin.createTopics(topics).values().entrySet()) {
                try {
                    created.getValue().get();
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof TopicExistsException)) {
                        throw new OutboxRelayException("Could not create topic " + created.getKey(), e.getCause());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new OutboxRelayException("Interrupted creating topics", e);
                }
            }
        }
        topicsCreated = true;
    }

    @Override
    public void close() {
        producer.close();
        dataSource.close();
    }

    private static HikariDataSource dataSource(OutboxRelayProperties.Database database) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("outbox-relay");
        config.setJdbcUrl(database.url());
        config.setUsername(database.username());
        config.setPassword(database.password());
        config.setMaximumPoolSize(2);
        return new HikariDataSource(config);
    }

    private static Properties producerConfig(OutboxRelayProperties properties) {
        Properties config = new Properties();
        config.putAll(
                Map.of(
                        ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, properties.bootstrapServers(),
                        ProducerConfig.CLIENT_ID_CONFIG, "plumb-outbox-relay",
                        ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true",
                        ProducerConfig.ACKS_CONFIG, "all"));
        return config;
    }

    private static Row row(ResultSet row, int rowNumber) throws SQLException {
        return new Row(
                row.getLong("id"),
                row.getString("topic"),
                row.getString("aggregate_id"),
                envelope(row));
    }

    /** The record's value: the ADR 0009 envelope, as JSON. */
    private static String envelope(ResultSet row) throws SQLException {
        ObjectNode envelope = JSON.createObjectNode();
        envelope.put("event_id", row.getString("event_id"));
        envelope.put("type", row.getString("type"));
        envelope.put("schema_version", row.getInt("schema_version"));
        envelope.put("aggregate_type", row.getString("aggregate_type"));
        envelope.put("aggregate_id", row.getString("aggregate_id"));
        envelope.put("aggregate_version", row.getLong("aggregate_version"));
        envelope.put("occurred_at", row.getObject("occurred_at", OffsetDateTime.class).toInstant().toString());
        envelope.put("traceparent", row.getString("traceparent"));
        envelope.set("payload", JSON.readTree(row.getString("payload")));
        return JSON.writeValueAsString(envelope);
    }

    private record Row(long id, String topic, String aggregateId, String envelope) {}
}
