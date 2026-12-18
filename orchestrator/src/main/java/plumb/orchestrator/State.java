package plumb.orchestrator;

/**
 * A payment's or an attempt's state (design doc section 6). One set of names for both methods'
 * transition tables, shared where the meaning matches. So far the risk decline, review and step up,
 * the card table's happy path, void and expiry, and the ACH table's submit, success, cancel, failure
 * and return; the rest of both tables comes with the tickets that need it.
 */
enum State {
    CREATED(null, null),
    /** A risk decline, before any PSP call: final, and it posts nothing. */
    DECLINED(CREATED, CREATED),
    AUTHORIZING(CREATED, null),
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
    CAPTURED(CAPTURING, null),
    VOIDING(AUTHORIZED, null),
    VOIDED(VOIDING, null),
    /** The PSP let the authorization lapse: final, and it posts nothing. */
    EXPIRED(AUTHORIZED, null),
    SUBMITTING(null, CREATED),
    /** The PSP accepted the debit; the bank is working on it. */
    PROCESSING(null, SUBMITTING),
    /** The debit succeeded. Not final: a payer ACH return can still follow. */
    SUCCEEDED(null, PROCESSING),
    CANCELING(null, PROCESSING),
    CANCELED(null, CANCELING),
    /**
     * Final, and it posts nothing. A card whose payer failed or abandoned step up; an ACH debit
     * that failed (any return code until automatic retries come, #103), which the PSP had accepted,
     * so a failed ACH attempt has been through <i>processing</i>.
     */
    FAILED(AWAITING_STEP_UP, PROCESSING),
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
