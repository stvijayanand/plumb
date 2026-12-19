package plumb.orchestrator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.time.Instant;
import java.util.UUID;

/**
 * What one transaction changed, gathered as it goes and written at its end by {@link Payments}: the
 * payments, attempts and refunds whose state changed, each with the transition that led there, the
 * reconciliation breaks raised against them, and the ledger recordings the changes imply. Not shared between transactions or threads.
 */
final class PaymentChanges {

    /** A state change: {@code from} is null for a payment or attempt just created. */
    record Transition(State from, State to) {

        Transition then(State next) {
            return new Transition(from, next);
        }
    }

    /** A refund's state change: {@code from} is null for a refund just requested. */
    record RefundTransition(RefundState from, RefundState to) {

        RefundTransition then(RefundState next) {
            return new RefundTransition(from, next);
        }
    }

    /**
     * A reconciliation break raised against the payment: about a PSP fact, or, with no fact, about
     * the PSP's answer {@code pspAnswer} to a resend.
     *
     * @param attempt the attempt the fact is about, in the state the fact contradicts
     * @param refundId the refund the break is about, if it is about one
     */
    record RaisedBreak(
            UUID breakId,
            String kind,
            Payments.Attempt attempt,
            PspFact fact,
            String pspAnswer,
            UUID refundId,
            Instant raisedAt) {}

    /**
     * One payment's changes: its own, its attempts' and its refunds' in the order they first
     * changed, and the reconciliation breaks raised against it.
     */
    static final class Changed {
        Transition payment;
        final Map<UUID, Transition> attempts = new LinkedHashMap<>();
        final Map<UUID, RefundTransition> refunds = new LinkedHashMap<>();
        final List<RaisedBreak> breaks = new ArrayList<>();
    }

    final Map<UUID, Changed> payments = new LinkedHashMap<>();
    final List<Runnable> ledgerRecordings = new ArrayList<>();

    void payment(UUID paymentId, State from, State to) {
        Changed changed = payments.computeIfAbsent(paymentId, id -> new Changed());
        changed.payment = changed.payment == null ? new Transition(from, to) : changed.payment.then(to);
    }

    void raisedBreak(UUID paymentId, RaisedBreak raised) {
        payments.computeIfAbsent(paymentId, id -> new Changed()).breaks.add(raised);
    }

    void refund(UUID paymentId, UUID refundId, RefundState from, RefundState to) {
        payments.computeIfAbsent(paymentId, id -> new Changed())
                .refunds
                .merge(refundId, new RefundTransition(from, to), (first, next) -> first.then(next.to()));
    }

    void attempt(UUID paymentId, UUID attemptId, State from, State to) {
        payments.computeIfAbsent(paymentId, id -> new Changed())
                .attempts
                .merge(attemptId, new Transition(from, to), (first, next) -> first.then(next.to()));
    }
}
