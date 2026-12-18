package plumb.orchestrator;

/**
 * A payment's or an attempt's state (design doc section 6). The card transition table's happy
 * path and void so far; the rest of both tables comes with the tickets that need it.
 */
enum State {
    CREATED(null),
    AUTHORIZING(CREATED),
    AUTHORIZED(AUTHORIZING),
    CAPTURING(AUTHORIZED),
    CAPTURED(CAPTURING),
    VOIDING(AUTHORIZED),
    VOIDED(VOIDING);

    /** The state before this one on the card path that leads here. */
    private final State previous;

    State(State previous) {
        this.previous = previous;
    }

    String wireName() {
        return name().toLowerCase();
    }

    static State fromWireName(String name) {
        return valueOf(name.toUpperCase());
    }

    /**
     * Whether an attempt in this state has already been through {@code earlier}, on the card path
     * that led here: a PSP fact implying {@code earlier} is then a duplicate or out of order, and
     * is ignored. A voided attempt has been through <i>authorized</i> but never <i>captured</i>.
     */
    boolean hasBeenThrough(State earlier) {
        for (State state = this; state != null; state = state.previous) {
            if (state == earlier) {
                return true;
            }
        }
        return false;
    }
}
