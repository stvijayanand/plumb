package plumb.pspsimulator;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import plumb.pspsimulator.Scenario.Behaviour;

/**
 * One simulated PSP: its payments and refunds, its idempotency records, and the rules a real PSP
 * enforces. Every call answers with a {@link Reply} and never throws for PSP behaviour.
 *
 * <p>State is in memory and guarded by one lock. A call that hangs (a timeout or in-flight
 * scenario, chaos latency) hangs outside it.
 *
 * <p>Each payment and refund has at most one change scheduled on the simulated clock (its
 * {@code dueAt}): a step-up give-up, an authorization expiry, an ACH success or failure, a return,
 * a refund's success or failure. Moving the clock applies them in time order.
 */
@Component
final class Psp {

    static final String USD = "USD";
    static final String AUTHENTICATE_PAYER = "authenticate_payer";

    // ---- Requests. A resend must carry an equal request under the same key. ----

    /** {@code authenticate} asks for payer step-up; absent means false. */
    record AuthorizeRequest(String attemptId, Long amount, String currency, String cardToken, Boolean authenticate) {
        AuthorizeRequest {
            authenticate = Boolean.TRUE.equals(authenticate);
        }
    }

    record CaptureRequest(String attemptId, Long amount, String currency) {}

    record VoidRequest(String attemptId) {}

    record SubmitRequest(String attemptId, Long amount, String currency, String bankAccountToken) {}

    record CancelRequest(String attemptId) {}

    record RefundRequest(String refundId, String attemptId, Long amount, String currency) {}

    // ---- Answers. ----

    record PaymentView(
            String attemptId,
            String pspReference,
            String method,
            String state,
            long amount,
            long capturedAmount,
            long refundedAmount,
            String currency) {}

    record RefundView(
            String refundId,
            String attemptId,
            String pspReference,
            String state,
            long amount,
            String currency) {}

    /** {@code nextAction} is set only on an authorize that needs payer step-up (ActionRequired). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PaymentAnswer(String psp, PaymentView payment, Fact fact, String nextAction) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record RefundAnswer(String psp, RefundView refund, Fact fact) {}

    /**
     * A query's answer (#119): the payment and every fact the PSP has emitted about it so far, in
     * order, its refunds' facts left out, whatever happened to their webhooks.
     */
    record PaymentQueryAnswer(String psp, PaymentView payment, List<Fact> facts) {}

    /** A refund query's answer: the refund and every fact emitted about it so far, in order. */
    record RefundQueryAnswer(String psp, RefundView refund, List<Fact> facts) {}

    /** {@code partialCapture} is null where it doesn't apply (ACH). */
    record Capabilities(
            String psp, String method, Boolean partialCapture, boolean partialRefund, String cancelWindow) {}

    /** {@code emittedEventIds}: the facts a clock move emitted, in order; absent on a read. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ClockAnswer(String psp, Instant now, List<String> emittedEventIds) {}

    record ChaosAnswer(String psp, Chaos.Profile chaos) {}

    // ---- State. ----

    private enum PaymentState implements WireName {
        AWAITING_STEP_UP,
        AUTHORIZED,
        DECLINED,
        CAPTURED,
        VOIDED,
        EXPIRED,
        PROCESSING,
        SUCCEEDED,
        CANCELED,
        RETURNED,
        FAILED
    }

    private enum RefundState implements WireName {
        PENDING,
        SUCCEEDED,
        FAILED
    }

    private static final class Payment {
        final String attemptId;
        final String pspReference;
        final Method method;
        final Scenario scenario;
        final long amount;
        final long seq;
        PaymentState state;
        long captured;
        long refunded;
        /** When the payment's next scheduled change falls due, or null. */
        Instant dueAt;
        /** ACH: the end of the submit business day. */
        Instant cancelDeadline;
        int factsEmitted;
        /** Every fact emitted about the payment itself, in order: what a query answers. */
        final List<Fact> facts = new ArrayList<>();
        /** A fact held back (out-of-order scenario or chaos) until the next fact or clock move. */
        Webhooks.Entry heldFact;

        Payment(String attemptId, String pspReference, Method method, Scenario scenario, long amount, long seq) {
            this.attemptId = attemptId;
            this.pspReference = pspReference;
            this.method = method;
            this.scenario = scenario;
            this.amount = amount;
            this.seq = seq;
        }
    }

    private static final class Refund {
        final String refundId;
        final String pspReference;
        final Payment payment;
        final long amount;
        final long seq;
        RefundState state;
        /** When the refund's next scheduled change falls due, or null. */
        Instant dueAt;
        /** Every fact emitted about the refund, in order: what a query answers. */
        final List<Fact> facts = new ArrayList<>();

        Refund(String refundId, String pspReference, Payment payment, long amount, long seq) {
            this.refundId = refundId;
            this.pspReference = pspReference;
            this.payment = payment;
            this.amount = amount;
            this.seq = seq;
        }
    }

    /** What a key's first call left: the request, and its answer once it has one. */
    private record IdempotencyRecord(Operation operation, Object request, Reply reply) {}

    private final String psp;
    private final SimulatorProperties properties;
    private final SimulatedClock clock;
    private final Webhooks webhooks;
    private final ReentrantLock lock = new ReentrantLock();

    // Guarded by lock.
    private final Map<String, Payment> payments = new HashMap<>();
    private final Map<String, Refund> refunds = new HashMap<>();
    private final Map<String, IdempotencyRecord> idempotency = new HashMap<>();
    /** Every key that has had a first call, so a failure fires once per key. */
    private final Set<String> seenKeys = new HashSet<>();
    private long generation;
    /** Never reset, so references and event ids don't repeat within a process. */
    private long nextId = 1;
    /** While the clock moves: the event ids it emits. */
    private List<String> emittedOnMove;
    /** Read without the lock by {@link #down()}. */
    private volatile Chaos chaos = Chaos.OFF;

    Psp(SimulatorProperties properties, SimulatedClock clock, Webhooks webhooks) {
        this.psp = properties.name();
        this.properties = properties;
        this.clock = clock;
        this.webhooks = webhooks;
    }

    // ---- Card. ----

    Reply authorize(String key, AuthorizeRequest r) {
        Optional<Scenario> scenario = Scenario.of(r.cardToken(), Method.CARD);
        String invalid =
                firstProblem(
                        required(r.attemptId(), "attempt_id"),
                        money(r.amount(), r.currency()),
                        scenario.isEmpty() ? "unknown_card_token" : null);
        return call(key, Operation.AUTHORIZE, r, invalid, scenario::get, () -> {
            if (payments.containsKey(r.attemptId())) {
                return Reply.rejected(psp, "attempt_exists");
            }
            Payment p = newPayment(r.attemptId(), Method.CARD, scenario.get(), r.amount());
            switch (p.scenario.behaviour()) {
                case SOFT_DECLINE -> {
                    p.state = PaymentState.DECLINED;
                    return Reply.declined(psp, Decline.SOFT, "insufficient_funds");
                }
                case HARD_DECLINE -> {
                    p.state = PaymentState.DECLINED;
                    return Reply.declined(psp, Decline.HARD, "do_not_honor");
                }
                default -> {
                    if (r.authenticate()) {
                        p.state = PaymentState.AWAITING_STEP_UP;
                        p.dueAt = clock.instant().plus(properties.stepUpTimeout());
                        return Reply.of(202, new PaymentAnswer(psp, view(p), null, AUTHENTICATE_PAYER));
                    }
                    Fact authorized = authorizeNow(p);
                    if (p.scenario.behaviour() == Behaviour.UNREQUESTED_VOID) {
                        // The answer still reports the authorization; the void follows as a fact.
                        p.state = PaymentState.VOIDED;
                        p.dueAt = null;
                        emit(p, null, FactType.VOIDED, p.amount);
                    }
                    return paymentAnswer(200, p, authorized);
                }
            }
        });
    }

    private Fact authorizeNow(Payment p) {
        p.state = PaymentState.AUTHORIZED;
        p.dueAt = clock.instant().plus(properties.authorizationExpiry());
        return emit(p, null, FactType.AUTHORIZED, p.amount);
    }

    /** The payer's step-up outcome, reported through the admin API as if by the payer's bank. */
    Reply completeStepUp(String attemptId, boolean passed) {
        lock.lock();
        try {
            Payment p = payments.get(attemptId);
            if (p == null) {
                return Reply.noRecord(psp);
            }
            if (p.state != PaymentState.AWAITING_STEP_UP) {
                return Reply.rejected(psp, "not_awaiting_step_up");
            }
            return paymentAnswer(200, p, passed ? authorizeNow(p) : failStepUp(p));
        } finally {
            lock.unlock();
        }
    }

    private Fact failStepUp(Payment p) {
        p.state = PaymentState.FAILED;
        p.dueAt = null;
        return emit(p, null, FactType.AUTHENTICATION_FAILED, p.amount);
    }

    Reply capture(String key, CaptureRequest r) {
        String invalid = firstProblem(required(r.attemptId(), "attempt_id"), money(r.amount(), r.currency()));
        return call(key, Operation.CAPTURE, r, invalid, () -> scenarioOf(r.attemptId()), () -> {
            Payment p = payments.get(r.attemptId());
            Reply wrong = wrongCardState(p);
            if (wrong != null) {
                return wrong;
            }
            if (r.amount() > p.amount) {
                return Reply.rejected(psp, "capture_exceeds_authorized");
            }
            p.state = PaymentState.CAPTURED;
            p.captured = r.amount();
            p.dueAt = null;
            return paymentAnswer(200, p, emit(p, null, FactType.CAPTURED, p.captured));
        });
    }

    Reply voidPayment(String key, VoidRequest r) {
        String invalid = required(r.attemptId(), "attempt_id");
        return call(key, Operation.VOID, r, invalid, () -> scenarioOf(r.attemptId()), () -> {
            Payment p = payments.get(r.attemptId());
            Reply wrong = wrongCardState(p);
            if (wrong != null) {
                return wrong;
            }
            p.state = PaymentState.VOIDED;
            p.dueAt = null;
            return paymentAnswer(200, p, emit(p, null, FactType.VOIDED, p.amount));
        });
    }

    /** Capture and void need an authorized card payment. */
    private Reply wrongCardState(Payment p) {
        if (p == null) {
            return Reply.noPayment(psp);
        }
        if (p.method != Method.CARD) {
            return Reply.rejected(psp, "not_a_card_payment");
        }
        return switch (p.state) {
            case AUTHORIZED -> null;
            case AWAITING_STEP_UP -> Reply.rejected(psp, "awaiting_step_up");
            case CAPTURED -> Reply.rejected(psp, "already_captured");
            case VOIDED -> Reply.rejected(psp, "payment_voided");
            case DECLINED -> Reply.rejected(psp, "payment_declined");
            case EXPIRED -> Reply.rejected(psp, "authorization_expired");
            case FAILED -> Reply.rejected(psp, "payment_failed");
            default -> throw new IllegalStateException("Card payment in " + p.state);
        };
    }

    // ---- ACH. ----

    Reply submit(String key, SubmitRequest r) {
        Optional<Scenario> scenario = Scenario.of(r.bankAccountToken(), Method.ACH);
        String invalid =
                firstProblem(
                        required(r.attemptId(), "attempt_id"),
                        money(r.amount(), r.currency()),
                        scenario.isEmpty() ? "unknown_bank_account_token" : null);
        return call(key, Operation.SUBMIT, r, invalid, scenario::get, () -> {
            if (payments.containsKey(r.attemptId())) {
                return Reply.rejected(psp, "attempt_exists");
            }
            Payment p = newPayment(r.attemptId(), Method.ACH, scenario.get(), r.amount());
            Instant now = clock.instant();
            p.state = PaymentState.PROCESSING;
            boolean fails = p.scenario.behaviour() == Behaviour.DEBIT_FAILS;
            p.dueAt = BusinessDays.plus(now, fails ? properties.achFailureDays() : properties.achProcessingDays());
            p.cancelDeadline = BusinessDays.endOf(now);
            return paymentAnswer(202, p, emit(p, null, FactType.DEBIT_PROCESSING, p.amount));
        });
    }

    Reply cancel(String key, CancelRequest r) {
        String invalid = required(r.attemptId(), "attempt_id");
        return call(key, Operation.CANCEL, r, invalid, () -> scenarioOf(r.attemptId()), () -> {
            Payment p = payments.get(r.attemptId());
            if (p == null) {
                return Reply.noPayment(psp);
            }
            if (p.method != Method.ACH) {
                return Reply.rejected(psp, "not_an_ach_payment");
            }
            if (p.state == PaymentState.CANCELED) {
                return Reply.rejected(psp, "already_canceled");
            }
            if (p.state == PaymentState.FAILED) {
                return Reply.rejected(psp, "debit_failed");
            }
            if (p.state != PaymentState.PROCESSING || !clock.instant().isBefore(p.cancelDeadline)) {
                return Reply.rejected(psp, "too_late_to_cancel");
            }
            p.state = PaymentState.CANCELED;
            p.dueAt = null;
            return paymentAnswer(200, p, emit(p, null, FactType.CANCELED, p.amount));
        });
    }

    // ---- Refunds. ----

    Reply refund(String key, RefundRequest r) {
        String invalid =
                firstProblem(
                        required(r.refundId(), "refund_id"),
                        required(r.attemptId(), "attempt_id"),
                        money(r.amount(), r.currency()));
        return call(key, Operation.REFUND, r, invalid, () -> scenarioOf(r.attemptId()), () -> {
            if (refunds.containsKey(r.refundId())) {
                return Reply.rejected(psp, "refund_exists");
            }
            Payment p = payments.get(r.attemptId());
            if (p == null) {
                return Reply.noPayment(psp);
            }
            return p.method == Method.CARD ? refundCard(r, p) : refundAch(r, p);
        });
    }

    /** Partial and repeated, up to the captured amount; completes at once. */
    private Reply refundCard(RefundRequest r, Payment p) {
        if (p.state != PaymentState.CAPTURED) {
            return Reply.rejected(psp, "not_captured");
        }
        if (r.amount() > p.captured - p.refunded) {
            return Reply.rejected(psp, "refund_exceeds_captured");
        }
        Refund refund = newRefund(r, p);
        refund.state = RefundState.SUCCEEDED;
        p.refunded += refund.amount;
        return refundAnswer(200, refund, emit(p, refund, FactType.REFUND_SUCCEEDED, refund.amount));
    }

    /** Full and once only; pending for the processing period. */
    private Reply refundAch(RefundRequest r, Payment p) {
        if (p.state == PaymentState.RETURNED) {
            return Reply.rejected(psp, "debit_returned");
        }
        if (p.state != PaymentState.SUCCEEDED) {
            return Reply.rejected(psp, "debit_not_succeeded");
        }
        if (p.refunded > 0) {
            return Reply.rejected(psp, "already_refunded");
        }
        if (r.amount() != p.amount) {
            return Reply.rejected(psp, "partial_refund_not_supported");
        }
        Refund refund = newRefund(r, p);
        refund.state = RefundState.PENDING;
        refund.dueAt = BusinessDays.plus(clock.instant(), properties.achProcessingDays());
        p.refunded = refund.amount;
        return refundAnswer(202, refund, emit(p, refund, FactType.REFUND_PENDING, refund.amount));
    }

    // ---- Queries. ----

    Reply queryPayment(String attemptId) {
        Reply down = down();
        if (down != null) {
            return down;
        }
        lock.lock();
        try {
            Payment p = payments.get(attemptId);
            return p == null
                    ? Reply.noRecord(psp)
                    : Reply.of(200, new PaymentQueryAnswer(psp, view(p), List.copyOf(p.facts)));
        } finally {
            lock.unlock();
        }
    }

    Reply queryRefund(String refundId) {
        Reply down = down();
        if (down != null) {
            return down;
        }
        lock.lock();
        try {
            Refund refund = refunds.get(refundId);
            return refund == null
                    ? Reply.noRecord(psp)
                    : Reply.of(200, new RefundQueryAnswer(psp, refundView(refund), List.copyOf(refund.facts)));
        } finally {
            lock.unlock();
        }
    }

    Reply capabilities(String method) {
        Reply down = down();
        if (down != null) {
            return down;
        }
        return Method.fromWireName(method)
                .map(m -> Reply.of(
                        200, new Capabilities(psp, m.wireName(), m.partialCapture, m.partialRefund, m.cancelWindow)))
                .orElseGet(() -> Reply.invalid(psp, "unknown_method"));
    }

    // ---- Admin: clock. ----

    Reply clockNow() {
        return Reply.of(200, new ClockAnswer(psp, clock.instant(), null));
    }

    Reply advanceBy(Duration by) {
        lock.lock();
        try {
            return advanceTo(clock.instant().plus(by));
        } finally {
            lock.unlock();
        }
    }

    /**
     * The owner's push (ADR 0015): moves the clock to {@code to}, or, if it is already there or
     * later, changes nothing and still acknowledges.
     */
    Reply push(Instant to) {
        lock.lock();
        try {
            if (!to.isAfter(clock.instant())) {
                return Reply.of(200, new ClockAnswer(psp, clock.instant(), List.of()));
            }
            return advanceTo(to);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Moves the clock to {@code target}, applying every scheduled change that falls due on the
     * way, in time order and each at its own time. A change may schedule the next (a debit's
     * success schedules its return), which is applied too if it falls due before {@code target}.
     * Then releases every fact still held back, so a held fact is delivered at the latest when the
     * clock next moves.
     */
    Reply advanceTo(Instant target) {
        lock.lock();
        try {
            if (target.isBefore(clock.instant())) {
                return Reply.rejected(psp, "clock_cannot_move_backwards");
            }
            List<String> emitted = new ArrayList<>();
            emittedOnMove = emitted;
            try {
                for (Due next = nextDue(target); next != null; next = nextDue(target)) {
                    clock.moveTo(next.at());
                    next.apply().run();
                }
                clock.moveTo(target);
                payments.values().stream()
                        .filter(p -> p.heldFact != null)
                        .sorted(Comparator.comparingLong(p -> p.seq))
                        .forEach(this::releaseHeldFact);
            } finally {
                emittedOnMove = null;
            }
            return Reply.of(200, new ClockAnswer(psp, clock.instant(), List.copyOf(emitted)));
        } finally {
            lock.unlock();
        }
    }

    private record Due(Instant at, long seq, Runnable apply) {}

    /** The earliest scheduled change due by {@code target}, or null. */
    private Due nextDue(Instant target) {
        Due next = null;
        for (Payment p : payments.values()) {
            if (p.dueAt != null && !p.dueAt.isAfter(target)) {
                next = earlier(next, new Due(p.dueAt, p.seq, () -> fallDue(p)));
            }
        }
        for (Refund refund : refunds.values()) {
            if (refund.dueAt != null && !refund.dueAt.isAfter(target)) {
                next = earlier(next, new Due(refund.dueAt, refund.seq, () -> fallDue(refund)));
            }
        }
        return next;
    }

    private static Due earlier(Due a, Due b) {
        if (a == null) {
            return b;
        }
        int byTime = b.at().compareTo(a.at());
        return byTime < 0 || (byTime == 0 && b.seq() < a.seq()) ? b : a;
    }

    /** Applies a payment's scheduled change, at its due time (the clock is there). */
    private void fallDue(Payment p) {
        p.dueAt = null;
        AchReturnCode code = p.scenario.returnCode();
        switch (p.state) {
            case AWAITING_STEP_UP -> failStepUp(p);
            case AUTHORIZED -> {
                p.state = PaymentState.EXPIRED;
                emit(p, null, FactType.EXPIRED, p.amount);
            }
            case PROCESSING -> {
                if (p.scenario.behaviour() == Behaviour.DEBIT_FAILS) {
                    p.state = PaymentState.FAILED;
                    emit(p, null, FactType.DEBIT_FAILED, p.amount, code);
                } else {
                    p.state = PaymentState.SUCCEEDED;
                    if (p.scenario.behaviour() == Behaviour.RETURNED_AFTER_SUCCESS) {
                        p.dueAt = BusinessDays.plus(clock.instant(), properties.achReturnDays());
                    }
                    emit(p, null, FactType.DEBIT_SUCCEEDED, p.amount);
                }
            }
            case SUCCEEDED -> {
                p.state = PaymentState.RETURNED;
                emit(p, null, FactType.RETURN, p.amount, code);
            }
            default -> throw new IllegalStateException("Nothing falls due in " + p.state);
        }
    }

    /** Applies a refund's scheduled change: an ACH refund succeeds, or later fails. */
    private void fallDue(Refund refund) {
        refund.dueAt = null;
        Payment p = refund.payment;
        if (refund.state == RefundState.PENDING) {
            refund.state = RefundState.SUCCEEDED;
            if (p.scenario.behaviour() == Behaviour.REFUND_FAILS_AFTER_SUCCESS) {
                refund.dueAt = BusinessDays.plus(clock.instant(), properties.achReturnDays());
            }
            emit(p, refund, FactType.REFUND_SUCCEEDED, refund.amount);
        } else {
            refund.state = RefundState.FAILED;
            p.refunded -= refund.amount;
            emit(p, refund, FactType.REFUND_FAILED, refund.amount);
        }
    }

    // ---- Admin: chaos and reset. ----

    Reply setChaos(Chaos.Profile profile) {
        String problem = profile.problem();
        if (problem != null) {
            return Reply.invalid(psp, problem);
        }
        lock.lock();
        try {
            chaos = new Chaos(profile);
            return chaosNow();
        } finally {
            lock.unlock();
        }
    }

    Reply clearChaos() {
        lock.lock();
        try {
            chaos = Chaos.OFF;
            return chaosNow();
        } finally {
            lock.unlock();
        }
    }

    /** The profile in force; null when chaos is off. */
    Reply chaosNow() {
        Chaos current = chaos;
        return Reply.of(200, new ChaosAnswer(psp, current.on() ? current.profile : null));
    }

    /**
     * Clears every payment, refund, idempotency record, fact and the chaos profile; the clock goes
     * back to its start.
     */
    void reset() {
        lock.lock();
        try {
            payments.clear();
            refunds.clear();
            idempotency.clear();
            seenKeys.clear();
            generation++;
            chaos = Chaos.OFF;
            clock.reset();
            webhooks.reset();
        } finally {
            lock.unlock();
        }
    }

    // ---- The call pipeline: validation, idempotency, then the failure, then the operation. ----

    /**
     * Runs a mutating call under its PSP idempotency key. An invalid request (400) runs nothing and
     * stores nothing. A key's first call may fire a failure, from the payment's scenario or else
     * from chaos; a resend gets the stored answer, or runs for real if the first call stored
     * nothing (a 5xx without side effect, a 429, a {@code no_payment}).
     *
     * @param invalid why the request is invalid, or null
     */
    private Reply call(
            String key,
            Operation op,
            Object request,
            String invalid,
            Supplier<Scenario> scenarioOf,
            Supplier<Reply> operation) {
        if (key == null || key.isBlank()) {
            return Reply.invalid(psp, "missing_idempotency_key");
        }
        if (invalid != null) {
            return Reply.invalid(psp, invalid);
        }
        Reply down = down();
        if (down != null) {
            return down;
        }
        Behaviour failure;
        Duration latency = Duration.ZERO;
        Reply reply = null;
        long callGeneration;
        lock.lock();
        try {
            IdempotencyRecord existing = idempotency.get(key);
            if (existing != null) {
                if (existing.operation() != op || !existing.request().equals(request)) {
                    return Reply.rejected(psp, "idempotency_key_reused");
                }
                if (existing.reply() == null) {
                    return Reply.retryLater(psp, "key_in_flight", properties.retryAfter());
                }
                return existing.reply();
            }
            failure = null;
            if (seenKeys.add(key)) {
                Chaos.CallFault fault = chaos.nextCall();
                Scenario scenario = scenarioOf.get();
                failure = scenario == null ? null : scenario.failureOn(op);
                if (failure == null) {
                    failure = fault.failure();
                    latency = fault.latency();
                }
            }
            if (failure == Behaviour.RATE_LIMITED) {
                return Reply.retryLater(psp, "rate_limited", properties.retryAfter());
            }
            if (failure == Behaviour.ERROR_WITHOUT_EFFECT) {
                reply = Reply.serverError(psp);
            } else {
                callGeneration = generation;
                if (failure == Behaviour.IN_FLIGHT) {
                    idempotency.put(key, new IdempotencyRecord(op, request, null));
                } else {
                    reply = operation.get();
                    store(key, op, request, reply);
                }
                if (failure == Behaviour.IN_FLIGHT) {
                    lock.unlock();
                    try {
                        hang();
                    } finally {
                        lock.lock();
                    }
                    reply = finishInFlight(key, op, request, callGeneration, operation);
                } else if (failure == Behaviour.ERROR_WITH_EFFECT) {
                    reply = Reply.serverError(psp);
                }
            }
        } finally {
            lock.unlock();
        }
        if (failure == Behaviour.TIMEOUT_AFTER) {
            hang();
        }
        sleep(latency);
        return reply;
    }

    /** Called with the lock held, after the in-flight hang. */
    private Reply finishInFlight(
            String key, Operation op, Object request, long callGeneration, Supplier<Reply> operation) {
        if (generation != callGeneration) {
            return Reply.serverError(psp); // reset while in flight: the call never ran
        }
        Reply reply = operation.get();
        store(key, op, request, reply);
        return reply;
    }

    /** Stores a replayable answer under {@code key}, or frees the key for a real resend. */
    private void store(String key, Operation op, Object request, Reply reply) {
        if (reply.replayable()) {
            idempotency.put(key, new IdempotencyRecord(op, request, reply));
        } else {
            idempotency.remove(key);
        }
    }

    /** Chaos "all timeouts": the PSP is down. Hangs past the client timeout, then answers 500. */
    private Reply down() {
        if (!chaos.profile.allTimeouts()) {
            return null;
        }
        hang();
        return Reply.serverError(psp);
    }

    private void hang() {
        sleep(properties.hang());
    }

    private static void sleep(Duration duration) {
        if (duration.isZero()) {
            return;
        }
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- Helpers, called with the lock held. ----

    private Scenario scenarioOf(String attemptId) {
        Payment p = payments.get(attemptId);
        return p == null ? null : p.scenario;
    }

    private Payment newPayment(String attemptId, Method method, Scenario scenario, long amount) {
        long id = nextId++;
        Payment p = new Payment(attemptId, "pay_" + id, method, scenario, amount, id);
        payments.put(attemptId, p);
        return p;
    }

    private Refund newRefund(RefundRequest r, Payment p) {
        long id = nextId++;
        Refund refund = new Refund(r.refundId(), "re_" + id, p, r.amount(), id);
        refunds.put(refund.refundId, refund);
        return refund;
    }

    private Fact emit(Payment p, Refund refund, FactType type, long amount) {
        return emit(p, refund, type, amount, null);
    }

    /**
     * Records a PSP fact about {@code p} (or one of its refunds) at the current simulated time,
     * after the change it reports, and sends it as the payment's scenario, or else chaos, says.
     */
    private Fact emit(Payment p, Refund refund, FactType type, long amount, AchReturnCode code) {
        Fact fact =
                new Fact(
                        psp,
                        "evt_" + nextId++,
                        type.wireName(),
                        p.attemptId,
                        refund == null ? null : refund.refundId,
                        refund == null ? p.pspReference : refund.pspReference,
                        amount,
                        p.amount,
                        p.captured,
                        p.refunded,
                        code == null ? null : code.name(),
                        code == null ? null : code.category.wireName(),
                        USD,
                        clock.instant());
        (refund == null ? p.facts : refund.facts).add(fact);
        Chaos.WebhookFault fault = chaos.nextFact();
        switch (p.scenario.behaviour()) {
            case DUPLICATE_WEBHOOKS -> fault = Chaos.WebhookFault.DUPLICATE;
            case OUT_OF_ORDER_WEBHOOKS ->
                    fault = p.factsEmitted == 0 ? Chaos.WebhookFault.HOLD : Chaos.WebhookFault.NONE;
            default -> {}
        }
        if (fault == Chaos.WebhookFault.HOLD && p.heldFact == null) {
            p.heldFact = webhooks.hold(fact);
        } else {
            switch (fault) {
                case DROP -> webhooks.drop(fact);
                case DUPLICATE -> webhooks.send(fact, 2);
                default -> webhooks.send(fact, 1);
            }
            releaseHeldFact(p);
        }
        p.factsEmitted++;
        if (emittedOnMove != null) {
            emittedOnMove.add(fact.eventId());
        }
        return fact;
    }

    private void releaseHeldFact(Payment p) {
        if (p.heldFact != null) {
            webhooks.release(p.heldFact);
            p.heldFact = null;
        }
    }

    private PaymentView view(Payment p) {
        return new PaymentView(
                p.attemptId,
                p.pspReference,
                p.method.wireName(),
                p.state.wireName(),
                p.amount,
                p.captured,
                p.refunded,
                USD);
    }

    private Reply paymentAnswer(int status, Payment p, Fact fact) {
        return Reply.of(status, new PaymentAnswer(psp, view(p), fact, null));
    }

    private Reply refundAnswer(int status, Refund refund, Fact fact) {
        return Reply.of(status, new RefundAnswer(psp, refundView(refund), fact));
    }

    private RefundView refundView(Refund refund) {
        return new RefundView(
                refund.refundId, refund.payment.attemptId, refund.pspReference, refund.state.wireName(), refund.amount, USD);
    }

    // ---- Validation. ----

    private static String firstProblem(String... problems) {
        for (String problem : problems) {
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    private static String required(String value, String field) {
        return value == null || value.isBlank() ? "missing_" + field : null;
    }

    private static String money(Long amount, String currency) {
        if (amount == null) {
            return "missing_amount";
        }
        if (amount <= 0) {
            return "amount_not_positive";
        }
        if (!USD.equals(currency)) {
            return "currency_not_supported";
        }
        return null;
    }
}
