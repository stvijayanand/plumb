package plumb.pspsimulator;

/** How a decline is meant: soft may be retried, hard fails the payment (ADR 0008). */
enum Decline implements WireName {
    SOFT,
    HARD
}
