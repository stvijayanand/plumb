package plumb.orchestrator;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A payment as it is shown: in its {@code payments} events (payload version 1, serialized with
 * snake_case names) and in the payment API (camelCase).
 */
final class PaymentSnapshots {

    private PaymentSnapshots() {}

    static final String CURRENCY = "USD";

    record Transition(String from, String to) {

        static Transition of(PaymentChanges.Transition transition) {
            return new Transition(
                    transition.from() == null ? null : transition.from().wireName(),
                    transition.to().wireName());
        }
    }

    /** {@code reason} says why a fallback was used; it is null for a risk decision. */
    record RiskOutcome(String value, boolean fallback, String ruleSet, String fallbackPolicy, String reason) {

        static RiskOutcome of(Payments.Attempt attempt) {
            return attempt.riskOutcome()
                    .map(
                            o ->
                                    new RiskOutcome(
                                            o.value().wireName(),
                                            o.fallback(),
                                            o.ruleSet(),
                                            o.fallbackPolicy(),
                                            o.reason()))
                    .orElse(null);
        }
    }

    record PaymentAmounts(long authorized, long captured, long refunded) {

        static PaymentAmounts of(List<Payments.Attempt> attempts) {
            return new PaymentAmounts(
                    attempts.stream().mapToLong(Payments.Attempt::authorizedAmount).sum(),
                    attempts.stream().mapToLong(Payments.Attempt::capturedAmount).sum(),
                    0);
        }
    }

    record AttemptAmounts(long authorized, long captured) {}

    // ---- Events. ----

    /** An {@code attempt.updated} event's payload. */
    record AttemptUpdated(
            UUID paymentId,
            UUID attemptId,
            int number,
            String state,
            Transition transition,
            String psp,
            String pspReference,
            RiskOutcome riskOutcome,
            AttemptAmounts amounts,
            boolean counted,
            String uncountedReason,
            long version) {}

    /** A {@code payment.updated} event's payload. */
    record PaymentUpdated(
            UUID paymentId,
            String merchantId,
            String method,
            long amount,
            String currency,
            String invoiceReference,
            String state,
            Transition transition,
            PaymentAmounts amounts,
            List<AttemptView> attempts,
            long version) {}

    /** A {@code break.raised} event's payload: the break, and the fact it was raised for. */
    record BreakRaised(
            UUID breakId,
            String kind,
            UUID paymentId,
            String merchantId,
            UUID attemptId,
            String attemptState,
            String psp,
            String pspEventId,
            String factType,
            Long factAmount,
            Instant factOccurredAt,
            String pspAnswer,
            Instant raisedAt,
            long version) {}

    static BreakRaised breakRaised(
            Payments.Payment payment, PaymentChanges.RaisedBreak raised, long version) {
        PspFact fact = raised.fact();
        return new BreakRaised(
                raised.breakId(),
                raised.kind(),
                payment.id(),
                payment.merchantId(),
                raised.attempt().id(),
                raised.attempt().state().wireName(),
                raised.attempt().psp(),
                fact == null ? null : fact.eventId(),
                fact == null ? null : fact.type(),
                fact == null ? null : fact.amount(),
                fact == null ? null : fact.occurredAt(),
                raised.pspAnswer(),
                raised.raisedAt(),
                version);
    }

    static AttemptUpdated attempt(
            Payments.Payment payment,
            Payments.Attempt attempt,
            PaymentChanges.Transition transition,
            long version) {
        return new AttemptUpdated(
                payment.id(),
                attempt.id(),
                attempt.number(),
                attempt.state().wireName(),
                Transition.of(transition),
                attempt.psp(),
                attempt.pspReference().orElse(null),
                RiskOutcome.of(attempt),
                new AttemptAmounts(attempt.authorizedAmount(), attempt.capturedAmount()),
                attempt.counted(),
                attempt.uncountedReason().orElse(null),
                version);
    }

    static PaymentUpdated payment(
            Payments.Payment payment,
            List<Payments.Attempt> attempts,
            PaymentChanges.Transition transition,
            long version) {
        return new PaymentUpdated(
                payment.id(),
                payment.merchantId(),
                payment.method().wireName(),
                payment.amount(),
                CURRENCY,
                payment.invoiceReference(),
                payment.state().wireName(),
                Transition.of(transition),
                PaymentAmounts.of(attempts),
                attempts.stream().map(AttemptView::of).toList(),
                version);
    }

    // ---- The payment API. ----

    record AttemptView(
            UUID id,
            int number,
            String state,
            String psp,
            RiskOutcome riskOutcome,
            AttemptAmounts amounts,
            boolean counted,
            String uncountedReason) {

        static AttemptView of(Payments.Attempt attempt) {
            return new AttemptView(
                    attempt.id(),
                    attempt.number(),
                    attempt.state().wireName(),
                    attempt.psp(),
                    RiskOutcome.of(attempt),
                    new AttemptAmounts(attempt.authorizedAmount(), attempt.capturedAmount()),
                    attempt.counted(),
                    attempt.uncountedReason().orElse(null));
        }
    }

    /** A payment as {@code GET /payments/{id}} and the create's response show it. */
    record PaymentView(
            UUID id,
            String method,
            long amount,
            String currency,
            String invoiceReference,
            String state,
            PaymentAmounts amounts,
            List<AttemptView> attempts) {}

    static PaymentView view(Payments.Payment payment, List<Payments.Attempt> attempts) {
        return new PaymentView(
                payment.id(),
                payment.method().wireName(),
                payment.amount(),
                CURRENCY,
                payment.invoiceReference(),
                payment.state().wireName(),
                PaymentAmounts.of(attempts),
                attempts.stream().map(AttemptView::of).toList());
    }
}
