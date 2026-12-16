package plumb.ledger;

import java.time.LocalDate;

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

    static String settlement(String lineId) {
        return "settlement:" + lineId;
    }

    /** A merchant's part of a settlement line. */
    static String settlement(String lineId, String merchantId) {
        return "settlement:" + lineId + ":" + merchantId;
    }

    static String refund(String refundId) {
        return "refund:" + refundId;
    }

    /** A payer's ACH return of the payment: an ACH debit is returned at most once. */
    static String payerAchReturn(String paymentId) {
        return "payment:" + paymentId + ":ach-return";
    }

    /** A merchant's maturation run for a date. */
    static String maturation(LocalDate date, String merchantId) {
        return "maturation:" + date + ":" + merchantId;
    }

    /** A merchant's risk reserve release for a date. */
    static String reserveRelease(LocalDate date, String merchantId) {
        return "reserve-release:" + date + ":" + merchantId;
    }

    /** The expiry of the authorization whose pending entry has this business key. */
    static String expiryOf(String authorizationKey) {
        String suffix = ":authorization";
        if (!authorizationKey.startsWith("payment:") || !authorizationKey.endsWith(suffix)) {
            throw new IllegalArgumentException("Not an authorization's key: " + authorizationKey);
        }
        return authorizationKey.substring(0, authorizationKey.length() - suffix.length())
                + ":expiry";
    }
}
