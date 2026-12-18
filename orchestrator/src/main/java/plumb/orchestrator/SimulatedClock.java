package plumb.orchestrator;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The simulated clock (ADR 0015): one Postgres row, the one {@link Clock} every Java module in the
 * service reads business time from (the outbox's {@code occurred_at}, the orchestrator's own
 * times). It stands still until {@link ClockAdvances} moves it, and never moves backwards. The row
 * is inserted at {@code plumb.orchestrator.clock-start} the first time the clock is read, so the
 * time survives restarts and a fresh database starts where the simulators do.
 */
@Component
class SimulatedClock extends Clock {

    private final JdbcClient jdbc;
    private final Instant start;

    SimulatedClock(JdbcClient jdbc, OrchestratorProperties properties) {
        this.jdbc = jdbc;
        this.start = properties.clockStart();
    }

    @Override
    public Instant instant() {
        return read().orElseGet(
                () -> {
                    insertRow();
                    return read().orElseThrow();
                });
    }

    /** Inserts the row at the clock's start, unless it is there already. */
    private void insertRow() {
        jdbc.sql("INSERT INTO simulated_clock (now) VALUES (?) ON CONFLICT DO NOTHING")
                .param(start.atOffset(ZoneOffset.UTC))
                .update();
    }

    /** Moves the clock to {@code to}, unless it is already later. Only {@link ClockAdvances} moves it. */
    void moveTo(Instant to) {
        insertRow();
        jdbc.sql("UPDATE simulated_clock SET now = ? WHERE now <= ?")
                .params(to.atOffset(ZoneOffset.UTC), to.atOffset(ZoneOffset.UTC))
                .update();
    }

    private Optional<Instant> read() {
        return jdbc.sql("SELECT now FROM simulated_clock")
                .query((row, n) -> row.getObject("now", OffsetDateTime.class).toInstant())
                .optional();
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        throw new UnsupportedOperationException("The simulated clock is UTC only");
    }
}
