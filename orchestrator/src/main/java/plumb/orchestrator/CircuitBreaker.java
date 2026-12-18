package plumb.orchestrator;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * A circuit breaker around a call (ADR 0012): closed, it lets every call through and counts
 * failures in a row; at {@code failureThreshold} it opens and refuses every call for {@code
 * openFor}; then it lets one probe through (half-open). The probe's success closes it again, its
 * failure opens it for another {@code openFor}. Wall-clock time.
 */
final class CircuitBreaker {

    private enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    private final int failureThreshold;
    private final long openForNanos;
    private final LongSupplier nanoTime;

    private State state = State.CLOSED;
    private int failures;
    private long openedAt;

    CircuitBreaker(int failureThreshold, Duration openFor, LongSupplier nanoTime) {
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("failureThreshold must be at least 1");
        }
        this.failureThreshold = failureThreshold;
        this.openForNanos = openFor.toNanos();
        this.nanoTime = nanoTime;
    }

    /**
     * Whether a call may go ahead now. Each call let through must then report its {@link #success}
     * or {@link #failure}.
     */
    synchronized boolean allows() {
        return switch (state) {
            case CLOSED -> true;
            case OPEN -> {
                if (nanoTime.getAsLong() - openedAt < openForNanos) {
                    yield false;
                }
                state = State.HALF_OPEN;
                yield true;
            }
            // A probe is out: wait for it.
            case HALF_OPEN -> false;
        };
    }

    synchronized void success() {
        state = State.CLOSED;
        failures = 0;
    }

    synchronized void failure() {
        failures++;
        if (state == State.HALF_OPEN || failures >= failureThreshold) {
            state = State.OPEN;
            openedAt = nanoTime.getAsLong();
            failures = 0;
        }
    }
}
