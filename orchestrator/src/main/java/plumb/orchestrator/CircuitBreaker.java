package plumb.orchestrator;

import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * A circuit breaker around a call (ADR 0012): closed, it lets every call through and counts
 * failures in a row; at {@code failureThreshold} it opens and refuses every call for {@code
 * openFor}; then it lets one probe through (half-open). The probe's success closes it again, its
 * failure opens it for another {@code openFor}. Wall-clock time.
 *
 * <p>A probe that never reports, its call never sent, doesn't hold it half-open: once the probe has
 * been out {@code probeLostAfter}, longer than any call can take, another is let through (#137). A failure reported while it is open
 * changes nothing: its open period runs from when it opened. Any success closes it.
 */
final class CircuitBreaker {

    enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    private final int failureThreshold;
    private final long openForNanos;
    private final long probeLostAfterNanos;
    private final LongSupplier nanoTime;
    private final Consumer<State> onChange;

    private State state = State.CLOSED;
    private int failures;
    /** When it opened, while open; when the probe went out, while half-open. */
    private long stateSince;

    /** A breaker whose probe is presumed lost once out {@code openFor}. */
    CircuitBreaker(int failureThreshold, Duration openFor, LongSupplier nanoTime) {
        this(failureThreshold, openFor, openFor, nanoTime, changed -> {});
    }

    /**
     * A breaker whose probe is presumed lost once out {@code probeLostAfter}, and which tells
     * {@code onChange} each state it moves to, under its lock.
     */
    CircuitBreaker(
            int failureThreshold,
            Duration openFor,
            Duration probeLostAfter,
            LongSupplier nanoTime,
            Consumer<State> onChange) {
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("failureThreshold must be at least 1");
        }
        this.failureThreshold = failureThreshold;
        this.openForNanos = openFor.toNanos();
        this.probeLostAfterNanos = probeLostAfter.toNanos();
        this.nanoTime = nanoTime;
        this.onChange = onChange;
    }

    /**
     * Whether a call may go ahead now. Each call let through must then report its {@link #success}
     * or {@link #failure}.
     */
    synchronized boolean allows() {
        return switch (state) {
            case CLOSED -> true;
            // Open: a probe once open long enough. Half-open: a probe is out; wait for it, unless
            // it has been out so long it is lost.
            case OPEN, HALF_OPEN -> {
                long now = nanoTime.getAsLong();
                long wait = state == State.OPEN ? openForNanos : probeLostAfterNanos;
                if (now - stateSince < wait) {
                    yield false;
                }
                stateSince = now;
                moveTo(State.HALF_OPEN);
                yield true;
            }
        };
    }

    synchronized void success() {
        failures = 0;
        moveTo(State.CLOSED);
    }

    synchronized void failure() {
        if (state == State.OPEN) {
            return;
        }
        failures++;
        if (state == State.HALF_OPEN || failures >= failureThreshold) {
            stateSince = nanoTime.getAsLong();
            failures = 0;
            moveTo(State.OPEN);
        }
    }

    synchronized State state() {
        return state;
    }

    private void moveTo(State next) {
        if (next != state) {
            state = next;
            onChange.accept(next);
        }
    }
}
