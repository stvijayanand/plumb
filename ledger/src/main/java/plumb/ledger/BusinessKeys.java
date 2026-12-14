package plumb.ledger;

/**
 * Business keys: the source object an event happens exactly once for, plus the ledger event
 * (ADR 0004). An entry's id is a hash of its business key.
 */
final class BusinessKeys {

    private BusinessKeys() {}

    static String authorization(String paymentId) {
        return "payment:" + paymentId + ":authorization";
    }

    static String capture(String paymentId) {
        return "payment:" + paymentId + ":capture";
    }

    static String voidOf(String paymentId) {
        return "payment:" + paymentId + ":void";
    }
}
