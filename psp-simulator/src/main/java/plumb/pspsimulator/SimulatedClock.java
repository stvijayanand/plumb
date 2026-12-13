package plumb.pspsimulator;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.springframework.stereotype.Component;

/**
 * The instance's simulated clock (ADR 0013): the simulator never reads the wall clock for anything
 * a PSP client can see. It moves only when the admin API moves it, and never backwards. Callers
 * hold {@link Psp}'s lock while they move it.
 */
@Component
final class SimulatedClock extends Clock {

    private final Instant start;
    private volatile Instant now;

    SimulatedClock(SimulatorProperties properties) {
        this.start = properties.clockStart();
        this.now = start;
    }

    @Override
    public Instant instant() {
        return now;
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        throw new UnsupportedOperationException("The simulated clock is UTC only");
    }

    /** Moves the clock to {@code instant}, which must not be earlier than now. */
    void moveTo(Instant instant) {
        if (instant.isBefore(now)) {
            throw new IllegalArgumentException("The simulated clock never moves backwards");
        }
        now = instant;
    }

    void reset() {
        now = start;
    }
}
