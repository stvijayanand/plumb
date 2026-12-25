package plumb.orchestrator;

import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * An attempt's risk outcome (design doc section 3): the risk call, which holds no transaction or
 * lock, and T2, which commits the outcome and the state it leads to. Shared by a create request and
 * by the {@link Sweeper}, which resumes a payment stuck in <i>created</i> the way a replay would:
 * it asks the risk service again with the same attempt id, which answers with the decision it
 * logged.
 */
@Component
class AttemptRisk {

    /** The payment and its current attempt, as they stand before the PSP call. */
    record BeforePsp(Payments.Payment payment, Payments.Attempt attempt) {}

    private final TransactionTemplate transactions;
    private final Payments payments;
    private final RiskCheck riskCheck;
    private final RevokedMandates mandates;
    private final SimulatedClock clock;
    private final PspRouter router;

    AttemptRisk(
            TransactionTemplate transactions,
            Payments payments,
            RiskCheck riskCheck,
            RevokedMandates mandates,
            SimulatedClock clock,
            PspRouter router) {
        this.transactions = transactions;
        this.payments = payments;
        this.riskCheck = riskCheck;
        this.mandates = mandates;
        this.clock = clock;
        this.router = router;
    }

    /**
     * The risk call and T2, if no risk outcome is committed yet: the payment and its current
     * attempt as they then stand. If the last attempt closed uncounted, a create request opens the
     * next one on the same payment first, if the payment is still in <i>created</i> (the sweeper
     * takes up only payments with an attempt open, and cancels one abandoned there).
     * The risk call holds no transaction or lock, and a duplicate call for the same attempt gets
     * the decision the risk service already logged.
     */
    BeforePsp decide(UUID paymentId) {
        Payments.Payment payment = payments.payment(paymentId).orElseThrow();
        Payments.Attempt last = payments.attempts(paymentId).getLast();
        Payments.Attempt attempt =
                last.counted()
                        ? last
                        : transactions.execute(
                                status -> {
                                    // Only a payment still in created opens one: the sweeper may
                                    // have canceled it, abandoned, meanwhile.
                                    Payments.Payment locked = payments.lock(paymentId);
                                    Payments.Attempt current = payments.currentAttempt(paymentId);
                                    return current.counted() || locked.state() != State.CREATED
                                            ? current
                                            : payments.openAttempt(paymentId);
                                });
        if (attempt.state() != State.CREATED) {
            return new BeforePsp(payment, attempt);
        }
        Payments.RiskOutcome outcome =
                riskCheck.outcome(
                        new RiskClient.RiskRequest(
                                attempt.id(),
                                paymentId,
                                payment.merchantId(),
                                attempt.number(),
                                payment.method(),
                                payment.amount(),
                                payment.pspToken(),
                                payment.payer(),
                                riskPaymentMethod(payment)));

        // T2: the risk outcome, which never changes after, and the new state. A fallback that
        // declines closes the attempt uncounted and leaves the payment in created, and so does an
        // attempt with no PSP to go to, every circuit for its method open (PSP_UNAVAILABLE). An ACH debit
        // about to be submitted on a mandate revoked since the payment was created fails instead,
        // with no PSP call. An attempt going on to a PSP call is routed now; an ACH payment held for
        // review is routed when an analyst approves it. If another request
        // committed an outcome meanwhile, that one stands.
        Payments.Attempt decided =
                transactions.execute(
                        status -> {
                            payments.lock(paymentId);
                            Payments.Attempt current = payments.attempt(attempt.id()).orElseThrow();
                            if (current.state() != State.CREATED) {
                                return current;
                            }
                            payments.commitRiskOutcome(current, outcome);
                            if (outcome.riskUnavailable()) {
                                payments.closeUncounted(current, Payments.RISK_UNAVAILABLE, clock.instant());
                            } else {
                                State next = stateAfterRisk(payment.method(), outcome.value());
                                if (next == State.SUBMITTING && mandates.blockSubmit(payment)) {
                                    next = State.FAILED;
                                }
                                boolean toPsp = next == State.AUTHORIZING || next == State.SUBMITTING;
                                Optional<String> psp = toPsp ? router.route(payment.method()) : Optional.empty();
                                if (toPsp && psp.isEmpty()) {
                                    payments.closeUncounted(current, Payments.PSP_UNAVAILABLE, clock.instant());
                                } else {
                                    psp.ifPresent(name -> payments.route(current, name));
                                    payments.transition(current, next);
                                }
                            }
                            return payments.attempt(attempt.id()).orElseThrow();
                        });
        return new BeforePsp(payment, decided);
    }

    /** The payment method as risk is told of it: an ACH one has no country. */
    private static PayerContext.PaymentMethod riskPaymentMethod(Payments.Payment payment) {
        PayerContext.PaymentMethod method = payment.paymentMethod();
        return method != null && payment.method() == Method.ACH
                ? new PayerContext.PaymentMethod(method.fingerprint(), null)
                : method;
    }

    /**
     * The state a new attempt moves to on a risk outcome of this value (design doc section 3's
     * table): a card authorizes on approve, review and step up (with payer authentication), and
     * review holds it once authorized; ACH has no step up at the PSP, so step up holds it for
     * review before submit, like review.
     */
    private static State stateAfterRisk(Method method, RiskDecision value) {
        return switch (value) {
            case DECLINE -> State.DECLINED;
            case APPROVE -> method == Method.ACH ? State.SUBMITTING : State.AUTHORIZING;
            case REVIEW, STEP_UP -> method == Method.ACH ? State.IN_REVIEW : State.AUTHORIZING;
        };
    }
}
