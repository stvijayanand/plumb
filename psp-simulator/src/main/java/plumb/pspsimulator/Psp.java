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
 * scenario) hangs outside it.
 */
@Component
final class Psp {

    static final String USD = "USD";

    // ---- Requests. A resend must carry an equal request under the same key. ----

    record AuthorizeRequest(String attemptId, Long amount, String currency, String cardToken) {}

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

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PaymentAnswer(String psp, PaymentView payment, Fact fact) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record RefundAnswer(String psp, RefundView refund, Fact fact) {}

    /** {@code partialCapture} is null where it doesn't apply (ACH). */
    record Capabilities(
            String psp, String method, Boolean partialCapture, boolean partialRefund, String cancelWindow) {}

    record ClockAnswer(String psp, Instant now) {}

    // ---- State. ----

    private enum PaymentState implements WireName {
        AUTHORIZED,
        DECLINED,
        CAPTURED,
        VOIDED,
        PROCESSING,
        SUCCEEDED,
        CANCELED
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
        /** ACH: when the debit succeeds, while processing. */
        Instant dueAt;
        /** ACH: the end of the submit business day. */
        Instant cancelDeadline;
        int factsEmitted;
        /** Out-of-order scenario: the payment's first fact, while it's held back. */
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
        boolean succeeded;
        Instant dueAt;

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
    /** Every key that has had a first call, so a failure scenario fires once per key. */
    private final Set<String> seenKeys = new HashSet<>();
    private long generation;
    /** Never reset, so references and event ids don't repeat within a process. */
    private long nextId = 1;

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
                    p.state = PaymentState.AUTHORIZED;
                    return paymentAnswer(200, p, emit(p, null, FactType.AUTHORIZED, p.amount));
                }
            }
        });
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
            case CAPTURED -> Reply.rejected(psp, "already_captured");
            case VOIDED -> Reply.rejected(psp, "payment_voided");
            case DECLINED -> Reply.rejected(psp, "payment_declined");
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
            p.dueAt = BusinessDays.plus(now, properties.achProcessingDays());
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
        refund.succeeded = true;
        p.refunded += refund.amount;
        return refundAnswer(200, refund, emit(p, refund, FactType.REFUND_SUCCEEDED, refund.amount));
    }

    /** Full and once only; pending for the processing period. */
    private Reply refundAch(RefundRequest r, Payment p) {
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
        refund.dueAt = BusinessDays.plus(clock.instant(), properties.achProcessingDays());
        p.refunded = refund.amount;
        return refundAnswer(202, refund, emit(p, refund, FactType.REFUND_PENDING, refund.amount));
    }

    // ---- Queries. ----

    Reply queryPayment(String attemptId) {
        lock.lock();
        try {
            Payment p = payments.get(attemptId);
            return p == null ? Reply.noRecord(psp) : paymentAnswer(200, p, null);
        } finally {
            lock.unlock();
        }
    }

    Reply queryRefund(String refundId) {
        lock.lock();
        try {
            Refund refund = refunds.get(refundId);
            return refund == null ? Reply.noRecord(psp) : refundAnswer(200, refund, null);
        } finally {
            lock.unlock();
        }
    }

    Reply capabilities(String method) {
        return Method.fromWireName(method)
                .map(m -> Reply.of(
                        200, new Capabilities(psp, m.wireName(), m.partialCapture, m.partialRefund, m.cancelWindow)))
                .orElseGet(() -> Reply.invalid(psp, "unknown_method"));
    }

    // ---- Admin. ----

    Reply clockNow() {
        return Reply.of(200, new ClockAnswer(psp, clock.instant()));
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
     * Moves the clock to {@code target}, applying every change that fell due on the way, in time
     * order, each at its own time. Then releases every fact the out-of-order scenario still holds,
     * so a held fact is delivered at the latest when the clock next moves.
     */
    Reply advanceTo(Instant target) {
        lock.lock();
        try {
            if (target.isBefore(clock.instant())) {
                return Reply.rejected(psp, "clock_cannot_move_backwards");
            }
            record Due(Instant at, long seq, Runnable apply) {}
            List<Due> due = new ArrayList<>();
            for (Payment p : payments.values()) {
                if (p.state == PaymentState.PROCESSING && !p.dueAt.isAfter(target)) {
                    due.add(new Due(p.dueAt, p.seq, () -> {
                        p.state = PaymentState.SUCCEEDED;
                        p.dueAt = null;
                        emit(p, null, FactType.DEBIT_SUCCEEDED, p.amount);
                    }));
                }
            }
            for (Refund refund : refunds.values()) {
                if (!refund.succeeded && !refund.dueAt.isAfter(target)) {
                    due.add(new Due(refund.dueAt, refund.seq, () -> {
                        refund.succeeded = true;
                        emit(refund.payment, refund, FactType.REFUND_SUCCEEDED, refund.amount);
                    }));
                }
            }
            due.sort(Comparator.comparing(Due::at).thenComparingLong(Due::seq));
            for (Due d : due) {
                clock.moveTo(d.at());
                d.apply().run();
            }
            clock.moveTo(target);
            payments.values().stream()
                    .filter(p -> p.heldFact != null)
                    .sorted(Comparator.comparingLong(p -> p.seq))
                    .forEach(this::releaseHeldFact);
            return clockNow();
        } finally {
            lock.unlock();
        }
    }

    /** Clears every payment, refund, idempotency record and fact; the clock goes back to its start. */
    void reset() {
        lock.lock();
        try {
            payments.clear();
            refunds.clear();
            idempotency.clear();
            seenKeys.clear();
            generation++;
            clock.reset();
            webhooks.reset();
        } finally {
            lock.unlock();
        }
    }

    // ---- The call pipeline: validation, idempotency, then the scenario, then the operation. ----

    /**
     * Runs a mutating call under its PSP idempotency key. An invalid request (400) runs nothing and
     * stores nothing. A key's first call may fire the payment's failure scenario; a resend gets the
     * stored answer, or runs for real if the first call stored nothing (a 5xx without side effect,
     * a 429, a {@code no_payment}).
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
        Behaviour failure;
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
            Scenario scenario = seenKeys.add(key) ? scenarioOf.get() : null;
            failure = scenario == null ? null : scenario.failureOn(op);
            if (failure == Behaviour.RATE_LIMITED) {
                return Reply.retryLater(psp, "rate_limited", properties.retryAfter());
            }
            if (failure == Behaviour.ERROR_WITHOUT_EFFECT) {
                return Reply.serverError(psp);
            }
            callGeneration = generation;
            if (failure == Behaviour.IN_FLIGHT) {
                idempotency.put(key, new IdempotencyRecord(op, request, null));
            } else {
                reply = operation.get();
                store(key, op, request, reply);
            }
        } finally {
            lock.unlock();
        }

        if (failure == null) {
            return reply;
        }
        return switch (failure) {
            case ERROR_WITH_EFFECT -> Reply.serverError(psp);
            case TIMEOUT_AFTER -> {
                hang();
                yield reply;
            }
            case IN_FLIGHT -> {
                hang();
                yield finishInFlight(key, op, request, callGeneration, operation);
            }
            default -> throw new IllegalStateException("Unhandled failure " + failure);
        };
    }

    private Reply finishInFlight(
            String key, Operation op, Object request, long callGeneration, Supplier<Reply> operation) {
        lock.lock();
        try {
            if (generation != callGeneration) {
                return Reply.serverError(psp); // reset while in flight: the call never ran
            }
            Reply reply = operation.get();
            store(key, op, request, reply);
            return reply;
        } finally {
            lock.unlock();
        }
    }

    /** Stores a replayable answer under {@code key}, or frees the key for a real resend. */
    private void store(String key, Operation op, Object request, Reply reply) {
        if (reply.replayable()) {
            idempotency.put(key, new IdempotencyRecord(op, request, reply));
        } else {
            idempotency.remove(key);
        }
    }

    private void hang() {
        try {
            Thread.sleep(properties.hang());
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

    /**
     * Records a PSP fact about {@code p} (or one of its refunds) at the current simulated time,
     * after the change it reports, and sends it as the payment's scenario says.
     */
    private Fact emit(Payment p, Refund refund, FactType type, long amount) {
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
                        USD,
                        clock.instant());
        switch (p.scenario.behaviour()) {
            case DUPLICATE_WEBHOOKS -> webhooks.send(fact, 2);
            case OUT_OF_ORDER_WEBHOOKS -> {
                if (p.factsEmitted == 0) {
                    p.heldFact = webhooks.hold(fact);
                } else {
                    webhooks.send(fact, 1);
                    releaseHeldFact(p);
                }
            }
            default -> webhooks.send(fact, 1);
        }
        p.factsEmitted++;
        return fact;
    }

    private void releaseHeldFact(Payment p) {
        if (p.heldFact != null) {
            webhooks.release(p.heldFact);
            p.heldFact = null;
        }
    }

    private Reply paymentAnswer(int status, Payment p, Fact fact) {
        PaymentView view =
                new PaymentView(
                        p.attemptId,
                        p.pspReference,
                        p.method.wireName(),
                        p.state.wireName(),
                        p.amount,
                        p.captured,
                        p.refunded,
                        USD);
        return Reply.of(status, new PaymentAnswer(psp, view, fact));
    }

    private Reply refundAnswer(int status, Refund refund, Fact fact) {
        RefundView view =
                new RefundView(
                        refund.refundId,
                        refund.payment.attemptId,
                        refund.pspReference,
                        refund.succeeded ? "succeeded" : "pending",
                        refund.amount,
                        USD);
        return Reply.of(status, new RefundAnswer(psp, view, fact));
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
