package plumb.orchestrator;

/**
 * A refund's state (design doc section 6): <i>requested</i>, then <i>succeeded</i> or
 * <i>failed</i>. A refund is its own record, so its states are its own, not the payment's.
 *
 * <p><i>Requested</i> is in flight: the PSP refund, keyed {@code <refund id>:refund}, has been or
 * is about to be sent, or the PSP has accepted it and its success follows as a fact (ACH).
 * <i>Refund unknown</i> is its unknown-outcome twin, entered when the call gets no answer that says
 * what happened; like the payment's, it resolves only by a PSP fact, by a status query answering no
 * record (back to <i>requested</i>), or by a resend with the same PSP key. <i>Succeeded</i> is not
 * final: a refund can still fail after it succeeded.
 */
enum RefundState {
    REQUESTED,
    REFUND_UNKNOWN,
    SUCCEEDED,
    FAILED;

    /** Whether its PSP call is in flight or its outcome unknown: waiting on the PSP. */
    boolean inFlight() {
        return this == REQUESTED || this == REFUND_UNKNOWN;
    }

    String wireName() {
        return name().toLowerCase();
    }

    static RefundState fromWireName(String name) {
        return valueOf(name.toUpperCase());
    }
}
