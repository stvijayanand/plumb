package plumb.orchestrator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What one transaction changed, gathered as it goes and written at its end by {@link Payments}: the
 * payments and attempts whose state changed, each with the transition that led there, and the
 * ledger recordings the changes imply. Not shared between transactions or threads.
 */
final class PaymentChanges {

    /** A state change: {@code from} is null for a payment or attempt just created. */
    record Transition(State from, State to) {

        Transition then(State next) {
            return new Transition(from, next);
        }
    }

    /** One payment's changes: its own, and its attempts' in the order they first changed. */
    static final class Changed {
        Transition payment;
        final Map<UUID, Transition> attempts = new LinkedHashMap<>();
    }

    final Map<UUID, Changed> payments = new LinkedHashMap<>();
    final List<Runnable> ledgerRecordings = new ArrayList<>();

    void payment(UUID paymentId, State from, State to) {
        Changed changed = payments.computeIfAbsent(paymentId, id -> new Changed());
        changed.payment = changed.payment == null ? new Transition(from, to) : changed.payment.then(to);
    }

    void attempt(UUID paymentId, UUID attemptId, State from, State to) {
        payments.computeIfAbsent(paymentId, id -> new Changed())
                .attempts
                .merge(attemptId, new Transition(from, to), (first, next) -> first.then(next.to()));
    }
}
