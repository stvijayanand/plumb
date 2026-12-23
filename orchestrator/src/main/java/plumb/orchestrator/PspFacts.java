package plumb.orchestrator;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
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
import plumb.ledger.Refund;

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
 * <i>return</i>, each from its call's unknown-outcome state too, a <i>debit failed</i> with R01
 * scheduling a reinitiation within the cap (#103, {@link Retries}); and refunds (#102): <i>refund
 * pending</i>, <i>refund succeeded</i> and <i>refund failed</i>, applied to the refund the fact
 * names, under its payment's row lock. Other fact types, and facts for an attempt or a refund
 * Plumb has no record of, are left unhandled: neither applied nor raised, and logged.
 *
 * <p>A fact that comes ahead of the one before it, while that one is lost or late, is applied with
 * the one it implies, not raised: an ACH <i>debit succeeded</i> or <i>debit failed</i> while the
 * submit's outcome is unknown, and a card's <i>expired</i> before its <i>authorized</i> has been
 * applied (#105), which records the authorization and then its expiry.
 *
 * <p>Two refund facts raise a reconciliation break and still apply, since each records what the
 * money did (design doc section 6): a refund that fails after it succeeded moves to <i>failed</i>
 * and posts nothing, so the refund the ledger recorded stands; and a payer ACH return of a payment
 * already refunded in full still posts, as does a full refund's success on a payment already
 * returned, and whichever came second raises that the payer was paid twice.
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

    /** The Nacha return code for insufficient funds: the one a failed debit is reinitiated for. */
    private static final String R01 = "R01";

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
    private final Refunds refunds;
    private final RevokedMandates mandates;
    private final ReconciliationBreaks breaks;
    private final Ledger ledger;
    private final Merchants merchants;
    private final Fees fees;
    private final Retries retries;
    private final OrchestratorProperties properties;

    PspFacts(
            Payments payments,
            Refunds refunds,
            RevokedMandates mandates,
            ReconciliationBreaks breaks,
            Ledger ledger,
            Merchants merchants,
            Fees fees,
            Retries retries,
            OrchestratorProperties properties) {
        this.payments = payments;
        this.refunds = refunds;
        this.mandates = mandates;
        this.breaks = breaks;
        this.ledger = ledger;
        this.merchants = merchants;
        this.fees = fees;
        this.retries = retries;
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
        if (fact.aboutARefund()) {
            return applyToRefund(payment, attempt, fact);
        }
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
                if (AUTHORIZES_FROM.contains(attempt.state())) {
                    // The authorization's own fact is late or lost (its outcome unknown, say), and
                    // the PSP has let the authorization lapse already: the expiry implies it.
                    authorizedThenExpired(payment, attempt, fact);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(payment, attempt, fact, State.EXPIRED);
            }
            case PspFact.DEBIT_PROCESSING -> {
                if (PROCESSES_FROM.contains(attempt.state())) {
                    payments.submitted(attempt, fact.pspReference(), fact.occurredAt());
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
                    // Nothing was posted for a debit that never succeeded, so nothing is. R01 is
                    // reinitiated, within the cap, unless the merchant was canceling it; any
                    // other code fails the payment.
                    revokeIfUnauthorized(payment, fact);
                    retries.failed(attempt, reinitiable(attempt, fact), fact.occurredAt());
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
        authorized(payment, attempt, fact, fact.occurredAt().plus(properties.psp(attempt.psp()).authorizationExpiry()));
    }

    /** The PSP authorized {@code fact.amount()}, and the authorization lapses at {@code expiresAt}. */
    private void authorized(Payments.Payment payment, Payments.Attempt attempt, PspFact fact, Instant expiresAt) {
        payments.authorized(attempt, fact.pspReference(), fact.amount(), fact.occurredAt());
        payments.transition(attempt, attempt.goesToReview() ? State.IN_REVIEW : State.AUTHORIZED);
        Authorization authorization =
                new Authorization(payment.id().toString(), payment.merchantId(), attempt.psp(), fact.amount(), expiresAt);
        payments.recordAtCommit(() -> ledger.recordAuthorization(authorization));
    }

    /**
     * The PSP's <i>expired</i> fact while its <i>authorized</i> fact hasn't been applied: the PSP
     * authorized the card and then let the authorization lapse. The attempt is authorized (or goes
     * to review, as its risk outcome says) and then expires, and the ledger records the
     * authorization's pending entry, expiring when the PSP let it lapse, for its expiry job to close.
     * As with an ACH debit's success while its submit's outcome is unknown, a fact that comes ahead
     * of the one before it is applied with it, not raised. The <i>authorized</i> fact, if it still
     * comes, is then ignored.
     */
    private void authorizedThenExpired(Payments.Payment payment, Payments.Attempt attempt, PspFact fact) {
        authorized(payment, attempt, fact, fact.occurredAt());
        payments.transition(payments.attempt(attempt.id()).orElseThrow(), State.EXPIRED);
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
        payments.succeeded(attempt, fact.occurredAt());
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
        Payments.Attempt returned = payments.attempt(attempt.id()).orElseThrow();
        refundedInFull(returned)
                .ifPresent(refund -> breaks.raise(ReconciliationBreaks.PAYER_PAID_TWICE, fact, returned, refund.id()));
    }

    /**
     * A refund fact, applied to the refund it names: <i>refund pending</i> notes the PSP accepted
     * it; <i>refund succeeded</i> records it through the ledger; <i>refund failed</i> moves it to
     * <i>failed</i> and posts nothing, and, after it succeeded, raises a break.
     */
    private Outcome applyToRefund(Payments.Payment payment, Payments.Attempt attempt, PspFact fact) {
        Optional<Refunds.Refund> found =
                refundId(fact).flatMap(refunds::refund).filter(r -> r.paymentId().equals(payment.id()));
        if (found.isEmpty()) {
            log.warn("PSP fact {} {} is for a refund Plumb doesn't know: {}", fact.psp(), fact.eventId(), fact.refundId());
            return Outcome.UNHANDLED;
        }
        Refunds.Refund refund = found.get();
        boolean inFlight = refund.state().inFlight();
        switch (fact.type()) {
            case PspFact.REFUND_PENDING -> {
                if (!inFlight) {
                    return ignore(fact, refund);
                }
                refunds.recordPspReference(refund, fact.pspReference());
                if (refund.state() == RefundState.REFUND_UNKNOWN) {
                    refunds.transition(refund, RefundState.REQUESTED);
                }
                return Outcome.APPLIED;
            }
            case PspFact.REFUND_SUCCEEDED -> {
                if (inFlight) {
                    refundSucceeded(payment, attempt, refund, fact);
                    return Outcome.APPLIED;
                }
                if (refund.state() == RefundState.SUCCEEDED || refund.posted()) {
                    // A duplicate, or out of order after the refund failed having succeeded.
                    return ignore(fact, refund);
                }
                // It failed without ever succeeding: the PSP contradicts itself.
                breaks.raise(ReconciliationBreaks.CONTRADICTORY_FACT, fact, attempt, refund.id());
                return Outcome.BREAK;
            }
            case PspFact.REFUND_FAILED -> {
                if (inFlight) {
                    // Nothing was posted for a refund that never succeeded, so nothing is.
                    refunds.transition(refund, RefundState.FAILED);
                    return Outcome.APPLIED;
                }
                if (refund.state() == RefundState.SUCCEEDED) {
                    // The ledger recorded it when it succeeded; nothing posts to undo that, and a
                    // person investigates.
                    refunds.transition(refund, RefundState.FAILED);
                    breaks.raise(ReconciliationBreaks.REFUND_FAILED_AFTER_SUCCESS, fact, attempt, refund.id());
                    return Outcome.APPLIED;
                }
                return ignore(fact, refund);
            }
            default -> {
                log.warn("PSP fact type {} isn't handled yet: {}", fact.type(), fact);
                return Outcome.UNHANDLED;
            }
        }
    }

    /**
     * The PSP refunded: the ledger records the refund, waterfall and due from merchant included. A
     * full refund of a payment the payer's bank has already returned paid the payer twice.
     */
    private void refundSucceeded(
            Payments.Payment payment, Payments.Attempt attempt, Refunds.Refund refund, PspFact fact) {
        refunds.recordPspReference(refund, fact.pspReference());
        refunds.succeeded(refund, fact.occurredAt());
        refunds.transition(refund, RefundState.SUCCEEDED);
        refunds.posted(refund);
        Refund recorded = new Refund(refund.id().toString(), payment.id().toString(), fact.amount());
        payments.recordAtCommit(() -> ledger.recordRefund(recorded));
        if (attempt.state() == State.RETURNED && refundedInFull(attempt).isPresent()) {
            breaks.raise(ReconciliationBreaks.PAYER_PAID_TWICE, fact, attempt, refund.id());
        }
    }

    /**
     * The attempt's last succeeded refund, if its succeeded refunds add up to all it captured: the
     * payer has had the whole payment back. A refund that failed after it succeeded doesn't count:
     * the PSP took that money back from the payer.
     */
    private Optional<Refunds.Refund> refundedInFull(Payments.Attempt attempt) {
        List<Refunds.Refund> posted =
                refunds.refunds(attempt.paymentId()).stream()
                        .filter(r -> r.attemptId().equals(attempt.id()) && r.state() == RefundState.SUCCEEDED)
                        .toList();
        long total = posted.stream().mapToLong(Refunds.Refund::amount).sum();
        return posted.isEmpty() || total < attempt.capturedAmount() ? Optional.empty() : Optional.of(posted.getLast());
    }

    private Outcome ignore(PspFact fact, Refunds.Refund refund) {
        log.debug("Ignoring PSP fact {} {}: refund {} is already {}", fact.psp(), fact.eventId(), refund.id(), refund.state());
        return Outcome.IGNORED;
    }

    private static Optional<UUID> refundId(PspFact fact) {
        try {
            return Optional.ofNullable(fact.refundId()).map(UUID::fromString);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * Whether a <i>debit failed</i> may be reinitiated: R01 (insufficient funds), Nacha's one code
     * for it, on a debit the merchant wasn't canceling.
     */
    private static boolean reinitiable(Payments.Attempt attempt, PspFact fact) {
        return R01.equals(fact.pspCode())
                && attempt.state() != State.CANCELING
                && attempt.state() != State.CANCEL_UNKNOWN;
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
