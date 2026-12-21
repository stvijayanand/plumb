package plumb.outbox;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
 * at a time, so only one is ever active (#128, failure-mode row 35): a relay polls only while it
 * holds the session-level advisory lock {@link #LOCK_KEY}, taken on a connection of its own, outside
 * the pool. Any other relay, such as a second orchestrator instance's, is a standby: each of its
 * runs tries the lock and, failing, returns without polling. When the active relay's lock
 * connection dies, Postgres releases the lock and a standby takes it at its next run, then carries
 * on from the oldest unpublished row. Runs in one process never overlap either. Delivery is at
 * least once.
 *
 * <p>The polls run on the pool, not the lock connection, so a batch can still be in flight when its
 * relay loses the lock. Each batch's transaction therefore first takes the transaction-level
 * advisory lock {@link #BATCH_LOCK_KEY}, and only then checks that its relay's lock connection
 * still holds {@link #LOCK_KEY}, before it locks any row. Batches of different relays thus never
 * overlap: a standby that has just taken over waits for the old holder's last batch to commit or
 * roll back, after its sends were acknowledged or failed, and then selects from the oldest row
 * still unpublished, so no key's events are reordered or skipped. A batch that finds its relay no
 * longer holds the lock touches nothing. Had the batch checked before taking the batch lock, a
 * standby could take over and start a batch between the check and the old holder's row locks, and
 * {@code SKIP LOCKED} would then let the two send one key's events out of order.
 *
 * <p>It connects to Postgres as its own role, through a small pool of its own and the lock
 * connection, and creates its topics, if they are missing, before it first publishes.
 */
public class OutboxRelay implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * The advisory lock the active relay holds, one per database: "plumb" in ASCII in the high five
     * bytes, then ADR 0009's number. A relay with an outbox in another database, such as the risk
     * service's, holds that database's lock.
     */
    static final long LOCK_KEY = 0x706C_756D_6200_0009L;

    /** Held by each batch's transaction, so two relays' batches never overlap. */
    static final long BATCH_LOCK_KEY = LOCK_KEY + 1;

    /** The lock connection's {@code application_name}, to find it in {@code pg_stat_activity}. */
    static final String LOCK_CONNECTION_NAME = "plumb-outbox-relay-lock";

    private final OutboxRelayProperties properties;
    private final Clock wallClock;
    private final HikariDataSource dataSource;
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final Producer<String, String> producer;

    /** Held for each run, so two runs never overlap and break per-key order. */
    private final ReentrantLock running = new ReentrantLock();

    /** The connection that holds, or tries for, {@link #LOCK_KEY}; null until a run opens it. */
    private Connection lockConnection;

    /** The lock connection's session while it holds {@link #LOCK_KEY}, otherwise null. */
    private LockSession lockSession;

    private volatile boolean topicsCreated;

    /** Runs after Kafka acknowledged a batch and before it is marked published: a test seam (#127). */
    private volatile Runnable beforeMark = () -> {};

    OutboxRelay(OutboxRelayProperties properties, Clock wallClock) {
        this.properties = properties;
        this.wallClock = wallClock;
        this.dataSource = dataSource(properties.datasource());
        this.jdbc = JdbcClient.create(dataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.producer = new KafkaProducer<>(producerConfig(properties), new StringSerializer(), new StringSerializer());
    }

    /**
     * Sets what runs after Kafka has acknowledged a batch and before the batch is marked published,
     * so a test can stop the relay there, as a crash between send and mark would (#127).
     */
    void beforeMarking(Runnable hook) {
        this.beforeMark = hook;
    }

    /**
     * Publishes every row that is unpublished and committed, a batch per transaction, until a batch
     * comes back short: how many it published. A standby, which cannot take the lock, publishes
     * nothing and returns 0.
     *
     * @throws RuntimeException if a send fails; that batch is rolled back and sent again next time
     */
    public int publishAll() {
        running.lock();
        try {
            if (!holdsLock()) {
                return 0;
            }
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
                            if (!stillHoldsLock()) {
                                return 0;
                            }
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
                            beforeMark.run();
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

    /**
     * Whether this relay holds {@link #LOCK_KEY}, taking it if it is free: on the lock connection it
     * has, if that is still alive, or else on a new one. A session-level advisory lock lasts as long
     * as its session, so a live connection that took it still holds it.
     */
    private boolean holdsLock() {
        try {
            if (lockConnection != null && !lockConnection.isValid(5)) {
                closeLockConnection();
            }
            if (lockConnection == null) {
                lockConnection = lockConnection(properties.datasource());
            }
            if (lockSession == null) {
                try (Statement statement = lockConnection.createStatement();
                        ResultSet result =
                                statement.executeQuery(
                                        "SELECT pg_try_advisory_lock(" + LOCK_KEY + "), pid, backend_start"
                                                + " FROM pg_stat_activity WHERE pid = pg_backend_pid()")) {
                    result.next();
                    lockSession =
                            result.getBoolean(1)
                                    ? new LockSession(result.getInt(2), result.getObject(3, OffsetDateTime.class))
                                    : null;
                }
            }
            return lockSession != null;
        } catch (SQLException e) {
            closeLockConnection();
            throw new OutboxRelayException("Could not take the outbox relay's advisory lock", e);
        }
    }

    /**
     * In a batch's transaction: takes {@link #BATCH_LOCK_KEY}, waiting for any other relay's batch
     * to end, and only then checks the lock connection's session still holds {@link #LOCK_KEY}. The
     * session is known by its pid and its start: Postgres reuses a dead session's pid, and another
     * relay's new lock connection could get it.
     */
    private boolean stillHoldsLock() {
        jdbc.sql("SELECT pg_advisory_xact_lock(?)").param(BATCH_LOCK_KEY).query().singleRow();
        return jdbc.sql(
                        """
                        SELECT EXISTS (
                            SELECT 1 FROM pg_locks JOIN pg_stat_activity USING (pid)
                            WHERE locktype = 'advisory' AND classid::bigint = ? AND objid::bigint = ?
                              AND objsubid = 1 AND granted AND pid = ? AND backend_start = ?)
                        """)
                .param(LOCK_KEY >>> 32)
                .param(LOCK_KEY & 0xFFFF_FFFFL)
                .param(lockSession.pid())
                .param(lockSession.backendStart())
                .query(Boolean.class)
                .single();
    }

    /** Closes the lock connection, which releases the lock if it holds it. */
    private void closeLockConnection() {
        lockSession = null;
        if (lockConnection != null) {
            try {
                lockConnection.close();
            } catch (SQLException e) {
                // Dead already, or about to be: either way its session's lock is gone.
            }
            lockConnection = null;
        }
    }

    /**
     * Sends the rows in order and waits for every acknowledgement. A send that has already failed,
     * as one does when it found no metadata within the send timeout, fails the batch at once: the
     * rest would each wait that long too (#127).
     */
    private void send(List<Row> rows) {
        List<Future<RecordMetadata>> acks = new ArrayList<>();
        for (Row row : rows) {
            Future<RecordMetadata> ack =
                    producer.send(new ProducerRecord<>(row.topic(), row.aggregateId(), row.envelope()));
            if (ack.isDone()) {
                awaitAck(ack);
            }
            acks.add(ack);
        }
        for (Future<RecordMetadata> ack : acks) {
            awaitAck(ack);
        }
    }

    private static void awaitAck(Future<RecordMetadata> ack) {
        try {
            ack.get();
        } catch (ExecutionException e) {
            throw new OutboxRelayException("Kafka did not acknowledge an outbox row", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OutboxRelayException("Interrupted waiting for Kafka", e);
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
        // After any run in progress, so it is not torn down mid-batch.
        running.lock();
        try {
            closeLockConnection();
            producer.close();
            dataSource.close();
        } finally {
            running.unlock();
        }
    }

    /** A connection outside the pool, so the lock is held as long as this relay lives. */
    private static Connection lockConnection(OutboxRelayProperties.Database database) throws SQLException {
        Properties config = new Properties();
        config.setProperty("user", database.username());
        if (database.password() != null) {
            config.setProperty("password", database.password());
        }
        config.setProperty("ApplicationName", LOCK_CONNECTION_NAME);
        return DriverManager.getConnection(database.url(), config);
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

    /**
     * Idempotent with {@code acks=all}, and bounded by the send timeout (#127): with Kafka down, a
     * send waits at most that long for metadata, and a record at most that long for its
     * acknowledgement, each request half of it so it is tried at least twice. The run then fails,
     * its batch rolls back and waits in Postgres, and a later run sends it once Kafka is back.
     */
    private static Properties producerConfig(OutboxRelayProperties properties) {
        long sendTimeoutMs = properties.sendTimeout().toMillis();
        Properties config = new Properties();
        config.putAll(
                Map.of(
                        ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, properties.bootstrapServers(),
                        ProducerConfig.CLIENT_ID_CONFIG, "plumb-outbox-relay",
                        ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true",
                        ProducerConfig.ACKS_CONFIG, "all",
                        ProducerConfig.MAX_BLOCK_MS_CONFIG, String.valueOf(sendTimeoutMs),
                        ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, String.valueOf(sendTimeoutMs),
                        ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, String.valueOf(sendTimeoutMs / 2)));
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

    /** A Postgres session: its pid, which Postgres reuses, and when it started, which tells them apart. */
    private record LockSession(int pid, OffsetDateTime backendStart) {}

    private record Row(long id, String topic, String aggregateId, String envelope) {}
}
