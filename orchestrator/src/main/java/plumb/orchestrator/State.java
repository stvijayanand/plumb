package plumb.orchestrator;

/**
 * A payment's or an attempt's state (design doc section 6). One set of names for both methods'
 * transition tables, shared where the meaning matches. So far the risk decline, the card table's happy
 * path, void and expiry, and the ACH table's submit, success, cancel, failure and return; the rest
 * of both tables comes with the tickets that need it.
 */
enum State {
    CREATED(null, null),
    /** A risk decline, before any PSP call: final, and it posts nothing. */
    DECLINED(CREATED, CREATED),
    AUTHORIZING(CREATED, null),
    AUTHORIZED(AUTHORIZING, null),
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
     * The debit failed (any return code until automatic retries come, #103): final, and it posts
     * nothing. The PSP accepted the debit before it failed, so a failed attempt has been through
     * <i>processing</i>.
     */
    FAILED(null, PROCESSING),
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
