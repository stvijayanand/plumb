package plumb.pspsimulator;

/**
 * The PSP facts this simulator reports: ADR 0008's list except settlement, plus
 * {@code REFUND_PENDING} (see the module README, "Beyond the spec").
 */
enum FactType implements WireName {
    AUTHORIZED,
    AUTHENTICATION_FAILED,
    CAPTURED,
    VOIDED,
    EXPIRED,
    DEBIT_PROCESSING,
    DEBIT_SUCCEEDED,
    DEBIT_FAILED,
    CANCELED,
    RETURN,
    REFUND_PENDING,
    REFUND_SUCCEEDED,
    REFUND_FAILED
}
