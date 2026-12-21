package plumb.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The relay lag metric (ADR 0009, #129): {@value #METRIC}, the age in seconds of the oldest outbox
 * row not yet published, or 0 when every row is. It rises while Kafka is down or the relay stalls,
 * and falls back once the relay catches up. Alerting on it (above 60 s) is for later.
 *
 * <p>The age is on Postgres's wall clock: each row records when it was written ({@code created_at},
 * at its insert), and the age is measured against the database's clock too, so a skewed application
 * clock cannot distort it, and the simulated clock (ADR 0015), on which {@code occurred_at} runs,
 * plays no part. Only committed rows count. Each read queries the database, through the
 * application's pool, so the value is as fresh as the scrape that reads it.
 *
 * <p>A Spring application with a {@link MeterRegistry}, such as one with the actuator, binds it on
 * its own; without one it is never read.
 */
class OutboxLag implements MeterBinder {

    static final String METRIC = "outbox.oldest_unpublished_age";

    private final JdbcClient jdbc;

    OutboxLag(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder(METRIC, this, OutboxLag::oldestUnpublishedAgeSeconds)
                .description("Age of the oldest unpublished outbox row, on the wall clock; 0 if none")
                .baseUnit("seconds")
                .register(registry);
    }

    private double oldestUnpublishedAgeSeconds() {
        return jdbc.sql(
                        """
                        SELECT COALESCE(EXTRACT(EPOCH FROM clock_timestamp() - min(created_at)), 0)
                        FROM outbox
                        WHERE published_at IS NULL
                        """)
                .query(Double.class)
                .single();
    }
}
