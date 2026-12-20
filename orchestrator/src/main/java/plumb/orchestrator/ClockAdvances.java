package plumb.orchestrator;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Moves the simulated clock (ADR 0015), forward only, one advance at a time, and drives both PSP
 * simulators with it. An advance moves in steps, stopping at every business-day boundary on the
 * way (midnight UTC before a weekday), wherever a due job has work (a scheduled retry falling due,
 * say), and at its target. Each step moves the clock's row, pushes
 * the new time to the simulators ({@link ClockPushes}), waits until every PSP fact they report
 * emitting is in the inbox and applies them, and only then runs the jobs due at that instant
 * ({@link DueJobs}). So a fact the PSP emitted on day 2 is applied before day 3's jobs run.
 */
@Component
class ClockAdvances {

    private static final Logger log = LoggerFactory.getLogger(ClockAdvances.class);

    private static final Duration FACT_POLL = Duration.ofMillis(20);

    private final SimulatedClock clock;
    private final ClockPushes pushes;
    private final Inbox inbox;
    private final InboxWorker inboxWorker;
    private final DueJobs dueJobs;
    private final Sweeper sweeper;
    private final OrchestratorProperties properties;

    /** Held for each advance, so two never interleave their steps. */
    private final ReentrantLock advancing = new ReentrantLock();

    ClockAdvances(
            SimulatedClock clock,
            ClockPushes pushes,
            Inbox inbox,
            InboxWorker inboxWorker,
            DueJobs dueJobs,
            Sweeper sweeper,
            OrchestratorProperties properties) {
        this.clock = clock;
        this.pushes = pushes;
        this.inbox = inbox;
        this.inboxWorker = inboxWorker;
        this.dueJobs = dueJobs;
        this.sweeper = sweeper;
        this.properties = properties;
    }

    Instant now() {
        return clock.instant();
    }

    /** Moves the clock forward by {@code by}, which must not be negative: the new time. */
    Instant advance(Duration by) {
        advancing.lock();
        try {
            Instant to = clock.instant().plus(by);
            moveTo(to);
            return to;
        } finally {
            advancing.unlock();
        }
    }

    /**
     * Moves the clock to {@code to}: the new time, or empty if {@code to} is earlier than now. Setting
     * the time the clock already stands at is a retry, and is answered like the first set.
     */
    Optional<Instant> set(Instant to) {
        advancing.lock();
        try {
            Instant now = clock.instant();
            if (to.isBefore(now)) {
                return Optional.empty();
            }
            if (to.equals(now)) {
                // A retry: run the step again, in case the first set stopped part way.
                step(to);
            } else {
                moveTo(to);
            }
            return Optional.of(to);
        } finally {
            advancing.unlock();
        }
    }

    /**
     * Steps to {@code to}: at each business-day boundary, and also wherever a due job has work
     * before the next stop (a retry falling due at 15:00, say), so it runs at its time and not at
     * the next boundary. Those times are looked up afresh after each step, since a step's facts and
     * jobs can schedule new ones.
     */
    private void moveTo(Instant to) {
        for (Instant step : steps(clock.instant(), to)) {
            Optional<Instant> due;
            while ((due = dueJobs.nextDue(clock.instant(), step)).isPresent()) {
                step(due.get());
            }
            step(step);
        }
    }

    private void step(Instant to) {
        sweeper.duringClockStep(
                () -> {
                    clock.moveTo(to);
                    awaitInInbox(pushes.push(to));
                    inboxWorker.applyAll();
                    dueJobs.runAt(to);
                });
    }

    /**
     * Waits until the inbox holds every fact the acknowledgements list, for {@code fact-patience}
     * at most: a webhook the PSP dropped never comes, and the step goes on without it.
     */
    private void awaitInInbox(List<ClockPushes.Acknowledged> acknowledged) {
        long deadline = System.nanoTime() + properties.clock().factPatience().toNanos();
        for (ClockPushes.Acknowledged ack : acknowledged) {
            Set<String> missing = new HashSet<>(ack.emittedEventIds());
            while (true) {
                missing.removeAll(inbox.holding(ack.psp(), missing));
                if (missing.isEmpty()) {
                    break;
                }
                if (System.nanoTime() > deadline) {
                    log.warn(
                            "PSP facts {} of {} aren't in the inbox after {}; the step goes on without them",
                            missing,
                            ack.psp(),
                            properties.clock().factPatience());
                    return;
                }
                try {
                    Thread.sleep(FACT_POLL);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while waiting for PSP facts", e);
                }
            }
        }
    }

    /**
     * Where an advance from {@code from} to {@code to} stops: each business-day boundary after
     * {@code from} and before {@code to}, then {@code to}.
     */
    static List<Instant> steps(Instant from, Instant to) {
        List<Instant> steps = new ArrayList<>();
        for (LocalDate day = LocalDate.ofInstant(from, ZoneOffset.UTC).plusDays(1);
                day.atStartOfDay(ZoneOffset.UTC).toInstant().isBefore(to);
                day = day.plusDays(1)) {
            if (BusinessDays.isBusinessDay(day)) {
                steps.add(day.atStartOfDay(ZoneOffset.UTC).toInstant());
            }
        }
        steps.add(to);
        return steps;
    }
}
