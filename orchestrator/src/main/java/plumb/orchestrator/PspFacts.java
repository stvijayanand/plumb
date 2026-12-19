package plumb.orchestrator;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import plumb.ledger.Authorization;
import plumb.ledger.Capture;
import plumb.ledger.Ledger;
import plumb.ledger.PayerAchReturn;

/**
 * The apply-PSP-fact function (failure-mode rule 1): the only code that changes a payment or
 * attempt in response to a PSP fact, whether the fact came in a PSP call's answer (a request's T3,
 * the capture worker, the {@link Sweeper}'s resend) or by webhook (the {@link InboxWorker}). It
 * locks the payment's row, which serialises them all, then applies the fact if a transition exists,
 * ignores it if the attempt has already been through the state the fact implies (a duplicate, or
 * out of order), and otherwise raises a reconciliation break and changes nothing. What it applies,
 * the ledger records in the same transaction, and the payment's events follow (see {@link
 * Payments}).
 *
 * <p>So far the card happy path, step up, review, void and expiry (<i>authorized</i>,
 * <i>authentication failed</i>, <i>captured</i>, <i>voided</i> and <i>expired</i>) and ACH:
 * <i>debit processing</i>, <i>debit succeeded</i>, <i>debit failed</i>, <i>canceled</i> and
 * <i>return</i>, each from its call's unknown-outcome state too. Other fact types, and facts for an
 * attempt Plumb has no record of, are left unhandled: neither applied nor raised, and logged.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class PspFacts {

    /** What applying a fact did. */
    enum Outcome {
        APPLIED,
        /** The attempt has already been through the state the fact implies: nothing changed. */
        IGNORED,
        /** Raised as a reconciliation break: nothing changed. */
        BREAK,
        /** A fact type no transition handles yet, or an unknown attempt: nothing changed. */
        UNHANDLED;

        String wireName() {
            return name().toLowerCase();
        }

        static Outcome fromWireName(String name) {
            return valueOf(name.toUpperCase());
        }
    }

    private static final Logger log = LoggerFactory.getLogger(PspFacts.class);

    /**
     * The states the PSP's <i>authorized</i> and <i>authentication failed</i> facts move a card
     * payment out of: the authorize is in flight, or the PSP waits for the payer's step up. A
     * step-up's fact can come before the authorize's answer is applied. Or the authorize's outcome
     * is unknown.
     */
    private static final Set<State> AUTHORIZES_FROM =
            EnumSet.of(State.AUTHORIZING, State.AWAITING_STEP_UP, State.AUTHORIZATION_UNKNOWN);

    /** The states the PSP's <i>captured</i> fact moves a card payment out of. */
    private static final Set<State> CAPTURES_FROM = EnumSet.of(State.CAPTURING, State.CAPTURE_UNKNOWN);

    /** The states the PSP's <i>voided</i> fact moves a card payment out of. */
    private static final Set<State> VOIDS_FROM = EnumSet.of(State.VOIDING, State.VOID_UNKNOWN);

    /** The states the PSP's <i>debit processing</i> fact moves an ACH payment out of. */
    private static final Set<State> PROCESSES_FROM = EnumSet.of(State.SUBMITTING, State.SUBMIT_UNKNOWN);

    /** The states the PSP's <i>canceled</i> fact moves an ACH payment out of. */
    private static final Set<State> CANCELS_FROM = EnumSet.of(State.CANCELING, State.CANCEL_UNKNOWN);

    /**
     * The states the PSP's <i>expired</i> fact moves a card payment out of: any in which the PSP
     * still holds the authorization, a capture's or void's outcome unknown included.
     */
    private static final Set<State> EXPIRES_FROM =
            EnumSet.of(
                    State.AUTHORIZED,
                    State.IN_REVIEW,
                    State.CAPTURING,
                    State.CAPTURE_UNKNOWN,
                    State.VOIDING,
                    State.VOID_UNKNOWN);

    /**
     * The states the PSP's <i>debit succeeded</i> fact moves an ACH payment out of: the debit is at
     * the bank, and a cancel still in flight, or of unknown outcome, lost the race; or the submit's
     * outcome is unknown and its <i>debit processing</i> fact was lost.
     */
    private static final Set<State> DEBIT_SUCCEEDS_FROM =
            EnumSet.of(State.PROCESSING, State.CANCELING, State.CANCEL_UNKNOWN, State.SUBMIT_UNKNOWN);

    /**
     * The states the PSP's <i>debit failed</i> fact moves an ACH payment out of: any before the
     * debit succeeded, unknown outcomes included.
     */
    private static final Set<State> DEBIT_FAILS_FROM =
            EnumSet.of(
                    State.SUBMITTING,
                    State.SUBMIT_UNKNOWN,
                    State.PROCESSING,
                    State.CANCELING,
                    State.CANCEL_UNKNOWN);

    private final Payments payments;
    private final RevokedMandates mandates;
    private final ReconciliationBreaks breaks;
    private final Ledger ledger;
    private final Merchants merchants;
    private final Fees fees;
    private final OrchestratorProperties properties;

    PspFacts(
            Payments payments,
            RevokedMandates mandates,
            ReconciliationBreaks breaks,
            Ledger ledger,
            Merchants merchants,
            Fees fees,
            OrchestratorProperties properties) {
        this.payments = payments;
        this.mandates = mandates;
        this.breaks = breaks;
        this.ledger = ledger;
        this.merchants = merchants;
        this.fees = fees;
        this.properties = properties;
    }

    Outcome apply(PspFact fact) {
        Optional<Payments.Attempt> found = payments.lockByAttempt(attemptId(fact));
        if (found.isEmpty()) {
            log.warn("PSP fact {} {} is for an attempt Plumb doesn't know", fact.psp(), fact.eventId());
            return Outcome.UNHANDLED;
        }
        Payments.Attempt attempt = found.get();
        Payments.Payment payment = payments.payment(attempt.paymentId()).orElseThrow();
        switch (fact.type()) {
            case PspFact.AUTHORIZED -> {
                if (AUTHORIZES_FROM.contains(attempt.state())) {
                    authorized(payment, attempt, fact);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(payment, attempt, fact, State.AUTHORIZED);
            }
            case PspFact.AUTHENTICATION_FAILED -> {
                if (AUTHORIZES_FROM.contains(attempt.state())) {
                    // The payer failed or abandoned step up: nothing was authorized, so nothing
                    // posts, and the attempt counts.
                    payments.transition(attempt, State.FAILED);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(payment, attempt, fact, State.FAILED);
            }
            case PspFact.CAPTURED -> {
                if (CAPTURES_FROM.contains(attempt.state())) {
                    captured(payment, attempt, fact);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(payment, attempt, fact, State.CAPTURED);
            }
            case PspFact.VOIDED -> {
                if (VOIDS_FROM.contains(attempt.state())) {
                    voided(payment, attempt);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(payment, attempt, fact, State.VOIDED);
            }
            case PspFact.EXPIRED -> {
                if (EXPIRES_FROM.contains(attempt.state())) {
                    // Posts nothing: the ledger's expiry job closes the pending entry once its
                    // grace period has passed, so an expiry is never recorded as a void.
                    payments.transition(attempt, State.EXPIRED);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(payment, attempt, fact, State.EXPIRED);
            }
            case PspFact.DEBIT_PROCESSING -> {
                if (PROCESSES_FROM.contains(attempt.state())) {
                    payments.recordPspReference(attempt, fact.pspReference());
                    payments.transition(attempt, State.PROCESSING);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(payment, attempt, fact, State.PROCESSING);
            }
            case PspFact.DEBIT_SUCCEEDED -> {
                if (DEBIT_SUCCEEDS_FROM.contains(attempt.state())) {
                    debitSucceeded(payment, attempt, fact);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(payment, attempt, fact, State.SUCCEEDED);
            }
            case PspFact.CANCELED -> {
                if (CANCELS_FROM.contains(attempt.state())) {
                    // Nothing was posted for a debit that never succeeded, so nothing is.
                    payments.transition(attempt, State.CANCELED);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(payment, attempt, fact, State.CANCELED);
            }
            case PspFact.DEBIT_FAILED -> {
                if (DEBIT_FAILS_FROM.contains(attempt.state())) {
                    // Nothing was posted for a debit that never succeeded, so nothing is. Every
                    // code fails the payment until R01 reinitiation comes with #103.
                    payments.transition(attempt, State.FAILED);
                    revokeIfUnauthorized(payment, fact);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(payment, attempt, fact, State.FAILED);
            }
            case PspFact.RETURN -> {
                if (attempt.state() == State.SUCCEEDED) {
                    returned(payment, attempt, fact);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(payment, attempt, fact, State.RETURNED);
            }
            default -> {
                log.warn("PSP fact type {} isn't handled yet: {}", fact.type(), fact);
                return Outcome.UNHANDLED;
            }
        }
    }

    /**
     * The PSP authorized the card: the ledger records the authorization's pending entry, and the
     * payment moves to <i>authorized</i>, or <i>in review</i> if that was its risk outcome, which
     * holds its capture until an analyst decides.
     */
    private void authorized(Payments.Payment payment, Payments.Attempt attempt, PspFact fact) {
        payments.authorized(attempt, fact.pspReference(), fact.amount());
        payments.transition(attempt, attempt.goesToReview() ? State.IN_REVIEW : State.AUTHORIZED);
        Authorization authorization =
                new Authorization(
                        payment.id().toString(),
                        payment.merchantId(),
                        attempt.psp(),
                        fact.amount(),
                        fact.occurredAt().plus(properties.psp(attempt.psp()).authorizationExpiry()));
        payments.recordAtCommit(() -> ledger.recordAuthorization(authorization));
    }

    private void captured(Payments.Payment payment, Payments.Attempt attempt, PspFact fact) {
        payments.captured(attempt, fact.amount());
        payments.transition(attempt, State.CAPTURED);
        // The tier's terms as they stand now, and capturedOn from when the PSP captured: a fact
        // applied late still matures from then.
        Capture capture =
                new Capture(
                        payment.id().toString(),
                        payment.merchantId(),
                        attempt.psp(),
                        fact.amount(),
                        fees.platformFee(payment.method(), fact.amount()),
                        fees.pspFee(attempt.psp(), payment.method(), fact.amount()),
                        LocalDate.ofInstant(fact.occurredAt(), ZoneOffset.UTC),
                        merchants.captureTerms(payment.merchantId()));
        payments.recordAtCommit(() -> ledger.recordCapture(capture));
    }

    /**
     * The ACH debit succeeded: recorded as a capture with no pending entry, under the tier's terms
     * as they stand now and with capturedOn from when the PSP says it succeeded.
     */
    private void debitSucceeded(Payments.Payment payment, Payments.Attempt attempt, PspFact fact) {
        payments.captured(attempt, fact.amount());
        payments.transition(attempt, State.SUCCEEDED);
        Capture capture =
                new Capture(
                        payment.id().toString(),
                        payment.merchantId(),
                        attempt.psp(),
                        fact.amount(),
                        fees.platformFee(payment.method(), fact.amount()),
                        fees.pspFee(attempt.psp(), payment.method(), fact.amount()),
                        LocalDate.ofInstant(fact.occurredAt(), ZoneOffset.UTC),
                        merchants.captureTerms(payment.merchantId()));
        payments.recordAtCommit(() -> ledger.recordAchSucceeded(capture));
    }

    /**
     * The payer's bank returned the succeeded debit: the ledger records a payer ACH return of the
     * whole debit, which it posts like a refund, waterfall and due from merchant included.
     */
    private void returned(Payments.Payment payment, Payments.Attempt attempt, PspFact fact) {
        payments.transition(attempt, State.RETURNED);
        revokeIfUnauthorized(payment, fact);
        PayerAchReturn achReturn = new PayerAchReturn(payment.id().toString(), fact.amount());
        payments.recordAtCommit(() -> ledger.recordPayerAchReturn(achReturn));
    }

    /** An unauthorized return code revokes the payer's mandate to the merchant. */
    private void revokeIfUnauthorized(Payments.Payment payment, PspFact fact) {
        if (fact.unauthorized()) {
            mandates.revoke(payment, fact.pspCode(), fact.occurredAt());
        }
    }

    /** The authorization is released: the ledger closes its pending entry and posts nothing. */
    private void voided(Payments.Payment payment, Payments.Attempt attempt) {
        payments.transition(attempt, State.VOIDED);
        payments.recordAtCommit(() -> ledger.recordVoid(payment.id().toString()));
    }

    private Outcome ignoreOrRaise(
            Payments.Payment payment, Payments.Attempt attempt, PspFact fact, State implied) {
        if (attempt.state().hasBeenThrough(payment.method(), implied)) {
            log.debug("Ignoring PSP fact {} {}: attempt {} is already {}", fact.psp(), fact.eventId(), attempt.id(), attempt.state());
            return Outcome.IGNORED;
        }
        breaks.raise(ReconciliationBreaks.CONTRADICTORY_FACT, fact, attempt);
        return Outcome.BREAK;
    }

    private static UUID attemptId(PspFact fact) {
        try {
            return UUID.fromString(fact.attemptId());
        } catch (IllegalArgumentException e) {
            return new UUID(0, 0);
        }
    }
}
