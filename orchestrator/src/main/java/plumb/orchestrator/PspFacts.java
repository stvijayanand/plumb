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

/**
 * The apply-PSP-fact function (failure-mode rule 1): the only code that changes a payment or
 * attempt in response to a PSP fact, whether the fact came in a PSP call's answer (a request's T3,
 * the capture worker) or by webhook (the {@link InboxWorker}), and later from the sweeper. It locks
 * the payment's row, which serialises them all, then applies the fact if a transition exists,
 * ignores it if the attempt has already been through the state the fact implies (a duplicate, or
 * out of order), and otherwise raises a reconciliation break and changes nothing. What it applies,
 * the ledger records in the same transaction, and the payment's events follow (see {@link
 * Payments}).
 *
 * <p>So far the card happy path, void and expiry: <i>authorized</i>, <i>captured</i>,
 * <i>voided</i> and <i>expired</i>.
 * Other fact types, and facts for an attempt Plumb has no record of, are left unhandled: neither
 * applied nor raised, and logged.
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
     * The states the PSP's <i>expired</i> fact moves a card payment out of: any in which the PSP
     * still holds the authorization. In review, capture unknown and void unknown join them when
     * their tickets add those states.
     */
    private static final Set<State> EXPIRES_FROM = EnumSet.of(State.AUTHORIZED, State.CAPTURING, State.VOIDING);

    private final Payments payments;
    private final ReconciliationBreaks breaks;
    private final Ledger ledger;
    private final Merchants merchants;
    private final Fees fees;
    private final OrchestratorProperties properties;

    PspFacts(
            Payments payments,
            ReconciliationBreaks breaks,
            Ledger ledger,
            Merchants merchants,
            Fees fees,
            OrchestratorProperties properties) {
        this.payments = payments;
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
                if (attempt.state() == State.AUTHORIZING) {
                    authorized(payment, attempt, fact);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(attempt, fact, State.AUTHORIZED);
            }
            case PspFact.CAPTURED -> {
                if (attempt.state() == State.CAPTURING) {
                    captured(payment, attempt, fact);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(attempt, fact, State.CAPTURED);
            }
            case PspFact.VOIDED -> {
                if (attempt.state() == State.VOIDING) {
                    voided(payment, attempt);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(attempt, fact, State.VOIDED);
            }
            case PspFact.EXPIRED -> {
                if (EXPIRES_FROM.contains(attempt.state())) {
                    // Posts nothing: the ledger's expiry job closes the pending entry once its
                    // grace period has passed, so an expiry is never recorded as a void.
                    payments.transition(attempt, State.EXPIRED);
                    return Outcome.APPLIED;
                }
                return ignoreOrRaise(attempt, fact, State.EXPIRED);
            }
            default -> {
                log.warn("PSP fact type {} isn't handled yet: {}", fact.type(), fact);
                return Outcome.UNHANDLED;
            }
        }
    }

    private void authorized(Payments.Payment payment, Payments.Attempt attempt, PspFact fact) {
        payments.authorized(attempt, fact.pspReference(), fact.amount());
        payments.transition(attempt, State.AUTHORIZED);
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

    /** The authorization is released: the ledger closes its pending entry and posts nothing. */
    private void voided(Payments.Payment payment, Payments.Attempt attempt) {
        payments.transition(attempt, State.VOIDED);
        payments.recordAtCommit(() -> ledger.recordVoid(payment.id().toString()));
    }

    private Outcome ignoreOrRaise(Payments.Attempt attempt, PspFact fact, State implied) {
        if (attempt.state().hasBeenThrough(implied)) {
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
