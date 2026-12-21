package plumb.outbox;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The purge of published outbox rows (ADR 0009, #129): deletes every row published longer ago than
 * the purge age, on the wall clock, as {@code published_at} is. Unpublished rows are never touched,
 * however old. It keeps the outbox small: published rows serve only debugging, and backfills read
 * the source tables, not the outbox.
 *
 * <p>It connects as the relay's role, {@code plumb_relay}, the only role with DELETE on the outbox,
 * through a one-connection pool of its own that holds no connection between purges. Each batch is
 * its own statement, deleting the oldest published rows first, so a purge after a long pause never
 * holds many row locks at once. The relay locks only unpublished rows, so the two never wait on
 * each other.
 */
public class OutboxPurge implements AutoCloseable {

    private final OutboxPurgeProperties properties;
    private final HikariDataSource dataSource;
    private final JdbcClient jdbc;

    OutboxPurge(OutboxPurgeProperties properties, OutboxRelayProperties.Database database) {
        this.properties = properties;
        this.dataSource = dataSource(database);
        this.jdbc = JdbcClient.create(dataSource);
    }

    /** Deletes every row published longer ago than the purge age before {@code now}: how many. */
    public int purge(Instant now) {
        OffsetDateTime before = now.minus(properties.age()).atOffset(ZoneOffset.UTC);
        int total = 0;
        int deleted;
        do {
            deleted =
                    jdbc.sql(
                                    """
                                    DELETE FROM outbox
                                    WHERE id IN (SELECT id FROM outbox
                                                 WHERE published_at < ?
                                                 ORDER BY published_at
                                                 LIMIT ?)
                                    """)
                            .params(before, properties.batchSize())
                            .update();
            total += deleted;
        } while (deleted == properties.batchSize());
        return total;
    }

    @Override
    public void close() {
        dataSource.close();
    }

    private static HikariDataSource dataSource(OutboxRelayProperties.Database database) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("outbox-purge");
        config.setJdbcUrl(database.url());
        config.setUsername(database.username());
        config.setPassword(database.password());
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(0);
        return new HikariDataSource(config);
    }
}
