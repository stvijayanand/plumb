package plumb.orchestrator;

import java.util.Optional;

/**
 * A payment's or an attempt's state (design doc section 6). One set of names for both methods'
 * transition tables, shared where the meaning matches: the risk decline, review and step up, the
 * card table's happy path, void and expiry, the ACH table's submit, success, cancel, failure and
 * return, every PSP call's unknown-outcome twin (#101), and automatic retries (#103).
 *
 * <p>An unknown-outcome state is entered when a PSP call gets no answer that says what happened. It
 * resolves only by a PSP fact, by a status query answering no record (back to its in-flight state),
 * or by a resend with the same PSP key: never a new key.
 */
enum State {
    CREATED(null, null),
    /** A risk decline, before any PSP call: final, and it posts nothing. */
    DECLINED(CREATED, CREATED),
    AUTHORIZING(CREATED, null),
    AUTHORIZATION_UNKNOWN(AUTHORIZING, null),
    /** The PSP waits for the payer to authenticate (step up): it gives up after 15 minutes. */
    AWAITING_STEP_UP(AUTHORIZING, null),
    AUTHORIZED(AUTHORIZING, null),
    /**
     * Held until an analyst decides: a card the PSP has authorized, its capture held; an ACH
     * payment before submit. A card moves here from <i>authorizing</i> on the PSP's
     * <i>authorized</i> fact, so it counts as having been through <i>authorized</i>: a duplicate of
     * that fact is ignored, never raised.
     */
    IN_REVIEW(AUTHORIZED, CREATED),
    CAPTURING(AUTHORIZED, null),
    CAPTURE_UNKNOWN(CAPTURING, null),
    CAPTURED(CAPTURING, null),
    VOIDING(AUTHORIZED, null),
    VOID_UNKNOWN(VOIDING, null),
    VOIDED(VOIDING, null),
    /** The PSP let the authorization lapse: final, and it posts nothing. */
    EXPIRED(AUTHORIZED, null),
    SUBMITTING(null, CREATED),
    SUBMIT_UNKNOWN(null, SUBMITTING),
    /** The PSP accepted the debit; the bank is working on it. */
    PROCESSING(null, SUBMITTING),
    /** The debit succeeded. Not final: a payer ACH return can still follow. */
    SUCCEEDED(null, PROCESSING),
    CANCELING(null, PROCESSING),
    CANCEL_UNKNOWN(null, CANCELING),
    /**
     * Final, and it posts nothing. An ACH debit canceled; or a payment of either method left in
     * <i>created</i> after an uncounted attempt, with no retry, which the sweeper cancels (#103):
     * only the payment moves, its attempts stay as they closed.
     */
    CANCELED(null, CANCELING),
    /**
     * Final, and it posts nothing. A card whose payer failed or abandoned step up, or that the PSP
     * declined; an ACH debit that failed, which the PSP had accepted, so a failed ACH attempt has
     * been through <i>processing</i>. An attempt that failed with a retry to come ends here too,
     * while its payment waits <i>retry scheduled</i>.
     */
    FAILED(AWAITING_STEP_UP, PROCESSING),
    /**
     * A payment's state only, never an attempt's: its last attempt failed (a card soft decline, an
     * ACH R01) with counted attempts left, and the next one opens when the retry falls due, or the
     * merchant's cancel moves it to <i>failed</i>.
     */
    RETRY_SCHEDULED(AUTHORIZING, PROCESSING),
    /** The payer's bank returned the succeeded debit: final. */
    RETURNED(null, SUCCEEDED);

    /** The state before this one on the card path that leads here, if it is on that path. */
    private final State previousOnCard;

    /** The state before this one on the ACH path that leads here, if it is on that path. */
    private final State previousOnAch;

    State(State previousOnCard, State previousOnAch) {
        this.previousOnCard = previousOnCard;
        this.previousOnAch = previousOnAch;
    }

    /**
     * The unknown-outcome twin of this in-flight state, where its PSP call's outcome is unknown; or
     * empty if this state makes no PSP call.
     */
    Optional<State> unknownTwin() {
        return Optional.ofNullable(
                switch (this) {
                    case AUTHORIZING -> AUTHORIZATION_UNKNOWN;
                    case CAPTURING -> CAPTURE_UNKNOWN;
                    case VOIDING -> VOID_UNKNOWN;
                    case SUBMITTING -> SUBMIT_UNKNOWN;
                    case CANCELING -> CANCEL_UNKNOWN;
                    default -> null;
                });
    }

    /** Whether this is an unknown-outcome state. */
    boolean isUnknown() {
        return inFlightTwin().isPresent();
    }

    /**
     * The in-flight state this unknown-outcome state goes back to when a status query finds no
     * record; or empty if this isn't an unknown-outcome state.
     */
    Optional<State> inFlightTwin() {
        for (State state : values()) {
            if (state.unknownTwin().filter(this::equals).isPresent()) {
                return Optional.of(state);
            }
        }
        return Optional.empty();
    }

    String wireName() {
        return name().toLowerCase();
    }

    static State fromWireName(String name) {
        return valueOf(name.toUpperCase());
    }

    /**
     * Whether an attempt of {@code method} in this state has already been through {@code earlier},
     * on that method's path that led here: a PSP fact implying {@code earlier} is then a duplicate
     * or out of order, and is ignored. A voided or expired card attempt has been through
     * <i>authorized</i> but never <i>captured</i>; a canceled or failed ACH attempt has been through
     * <i>processing</i> but never <i>succeeded</i>.
     */
    boolean hasBeenThrough(Method method, State earlier) {
        for (State state = this; state != null; state = state.previous(method)) {
            if (state == earlier) {
                return true;
            }
        }
        return false;
    }

    private State previous(Method method) {
        return switch (method) {
            case CARD -> previousOnCard;
            case ACH -> previousOnAch;
        };
    }
}
