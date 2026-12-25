package plumb.orchestrator;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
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

    /**
     * An {@code attempt.updated} event's risk outcome: {@link RiskOutcome} and the risk decision's
     * reason codes (v3).
     */
    record RiskOutcomeWithCodes(
            String value,
            boolean fallback,
            String ruleSet,
            String fallbackPolicy,
            String reason,
            List<String> reasonCodes) {

        static RiskOutcomeWithCodes of(Payments.Attempt attempt) {
            return attempt.riskOutcome()
                    .map(
                            o ->
                                    new RiskOutcomeWithCodes(
                                            o.value().wireName(),
                                            o.fallback(),
                                            o.ruleSet(),
                                            o.fallbackPolicy(),
                                            o.reason(),
                                            o.reasonCodes()))
                    .orElse(null);
        }
    }

    /** What a payment's response says of an attempt's risk outcome: never the rule set or reason codes. */
    record ApiRiskOutcome(String value, boolean fallback, String fallbackPolicy, String reason) {

        static ApiRiskOutcome of(Payments.Attempt attempt) {
            return attempt.riskOutcome()
                    .map(o -> new ApiRiskOutcome(o.value().wireName(), o.fallback(), o.fallbackPolicy(), o.reason()))
                    .orElse(null);
        }
    }

    record PaymentAmounts(long authorized, long captured, long refunded) {

        /** {@code refunded}: what the payment's succeeded refunds add up to. */
        static PaymentAmounts of(List<Payments.Attempt> attempts, long refunded) {
            return new PaymentAmounts(
                    attempts.stream().mapToLong(Payments.Attempt::authorizedAmount).sum(),
                    attempts.stream().mapToLong(Payments.Attempt::capturedAmount).sum(),
                    refunded);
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
            RiskOutcomeWithCodes riskOutcome,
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
            @JsonInclude(JsonInclude.Include.NON_NULL) PayerContext.Payer payer,
            @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("payment_method")
                    PayerContext.PaymentMethod paymentMethod,
            long version) {}

    /** A {@code refund.updated} event's payload. */
    record RefundUpdated(
            UUID refundId,
            UUID paymentId,
            String merchantId,
            UUID attemptId,
            long amount,
            String currency,
            String state,
            RefundTransitionView transition,
            String psp,
            String pspReference,
            long version) {}

    record RefundTransitionView(String from, String to) {

        static RefundTransitionView of(PaymentChanges.RefundTransition transition) {
            return new RefundTransitionView(
                    transition.from() == null ? null : transition.from().wireName(),
                    transition.to().wireName());
        }
    }

    /**
     * A {@code break.raised} event's payload: the break, the fact it was raised for, and the refund
     * it is about, if any.
     */
    record BreakRaised(
            UUID breakId,
            String kind,
            UUID paymentId,
            String merchantId,
            UUID attemptId,
            UUID refundId,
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
                raised.refundId(),
                raised.attempt().state().wireName(),
                // A fact's PSP: the attempt has none if it never reached one.
                fact == null ? raised.attempt().psp() : fact.psp(),
                fact == null ? null : fact.eventId(),
                fact == null ? null : fact.type(),
                fact == null ? null : fact.amount(),
                fact == null ? null : fact.occurredAt(),
                raised.pspAnswer(),
                raised.raisedAt(),
                version);
    }

    static RefundUpdated refund(
            Payments.Payment payment,
            Refunds.Refund refund,
            String psp,
            PaymentChanges.RefundTransition transition,
            long version) {
        return new RefundUpdated(
                refund.id(),
                payment.id(),
                payment.merchantId(),
                refund.attemptId(),
                refund.amount(),
                CURRENCY,
                refund.state().wireName(),
                RefundTransitionView.of(transition),
                psp,
                refund.pspReference().orElse(null),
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
                RiskOutcomeWithCodes.of(attempt),
                new AttemptAmounts(attempt.authorizedAmount(), attempt.capturedAmount()),
                attempt.counted(),
                attempt.uncountedReason().orElse(null),
                version);
    }

    static PaymentUpdated payment(
            Payments.Payment payment,
            List<Payments.Attempt> attempts,
            long refunded,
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
                PaymentAmounts.of(attempts, refunded),
                attempts.stream().map(AttemptView::of).toList(),
                payment.payer(),
                payment.paymentMethod(),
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

    /** An attempt as a payment's response shows it. */
    record ApiAttemptView(
            UUID id,
            int number,
            String state,
            String psp,
            ApiRiskOutcome riskOutcome,
            AttemptAmounts amounts,
            boolean counted,
            String uncountedReason) {

        static ApiAttemptView of(Payments.Attempt attempt) {
            return new ApiAttemptView(
                    attempt.id(),
                    attempt.number(),
                    attempt.state().wireName(),
                    attempt.psp(),
                    ApiRiskOutcome.of(attempt),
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
            List<ApiAttemptView> attempts,
            @JsonInclude(JsonInclude.Include.NON_NULL) PayerContext.Payer payer,
            @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("payment_method")
                    PayerContext.PaymentMethod paymentMethod) {}

    static PaymentView view(Payments.Payment payment, List<Payments.Attempt> attempts, long refunded) {
        return new PaymentView(
                payment.id(),
                payment.method().wireName(),
                payment.amount(),
                CURRENCY,
                payment.invoiceReference(),
                payment.state().wireName(),
                PaymentAmounts.of(attempts, refunded),
                attempts.stream().map(ApiAttemptView::of).toList(),
                payment.payer(),
                payment.paymentMethod());
    }

    /** A refund as {@code GET /payments/{id}/refunds/{refundId}} and the refund's response show it. */
    record RefundView(UUID id, UUID paymentId, long amount, String currency, String state) {

        static RefundView of(Refunds.Refund refund) {
            return new RefundView(
                    refund.id(), refund.paymentId(), refund.amount(), CURRENCY, refund.state().wireName());
        }
    }
}
