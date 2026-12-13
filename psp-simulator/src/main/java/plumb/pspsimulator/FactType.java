package plumb.pspsimulator;

/**
 * The PSP facts this simulator reports: the subset of ADR 0008's list that #62 builds, plus
 * {@code REFUND_PENDING} (see the module README, "Beyond the spec").
 */
enum FactType implements WireName {
    AUTHORIZED,
    CAPTURED,
    VOIDED,
    DEBIT_PROCESSING,
    DEBIT_SUCCEEDED,
    CANCELED,
    REFUND_PENDING,
    REFUND_SUCCEEDED
}
