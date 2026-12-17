package plumb.orchestrator;

/**
 * A payment's or an attempt's state (design doc section 6). The card transition table's happy
 * path so far; the rest of both tables comes with the tickets that need it.
 */
enum State {
    CREATED,
    AUTHORIZING,
    AUTHORIZED,
    CAPTURING,
    CAPTURED;

    String wireName() {
        return name().toLowerCase();
    }

    static State fromWireName(String name) {
        return valueOf(name.toUpperCase());
    }

    /**
     * Whether an attempt in this state has already been through {@code earlier}, on the card
     * happy path: a PSP fact implying {@code earlier} is then a duplicate or out of order, and is
     * ignored.
     */
    boolean hasBeenThrough(State earlier) {
        return ordinal() >= earlier.ordinal();
    }
}
