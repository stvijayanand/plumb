package plumb.pspsimulator;

/** A mutating PSP call: the operations of ADR 0008 that change a payment or a refund. */
enum Operation implements WireName {
    AUTHORIZE(Method.CARD),
    CAPTURE(Method.CARD),
    VOID(Method.CARD),
    SUBMIT(Method.ACH),
    CANCEL(Method.ACH),
    /** Refund applies to both methods. */
    REFUND(null);

    private final Method method;

    Operation(Method method) {
        this.method = method;
    }

    boolean appliesTo(Method m) {
        return method == null || method == m;
    }
}
