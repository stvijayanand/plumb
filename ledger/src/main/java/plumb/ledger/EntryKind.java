package plumb.ledger;

/** The business event an entry records, which decides how its lines count toward balances. */
public enum EntryKind {
    /**
     * A pending entry for a card authorization hold. Its lines count toward pending totals until a
     * closing entry closes it.
     */
    AUTHORIZATION,
    /**
     * Closes a pending entry and posts nothing. Its lines repeat the pending entry's, as a
     * TigerBeetle void transfer does, and count toward no balance.
     */
    VOID,
    /**
     * A posted entry for a capture: the captured amount and both fees. It closes the
     * authorization's pending entry when there is one; an ACH capture has none.
     */
    CAPTURE,
    /**
     * A posted entry for a PSP settlement line: the line's own entry (FBO cash / PSP clearing and
     * the margin sweep), or one merchant's part of it (unsettled to risk reserve and maturing or
     * available).
     */
    SETTLEMENT,
    /**
     * A posted entry for one merchant's maturation on a date: Dr maturing / Cr available for every
     * maturity bucket due on that date or earlier.
     */
    MATURATION,
    /**
     * A posted entry for a refund: Dr the merchant payable account where the payment's money is /
     * Cr PSP clearing.
     */
    REFUND,
    /**
     * A posted entry for a payer's ACH return: the same lines as a refund of the same amount.
     */
    PAYER_ACH_RETURN,
    /**
     * A posted entry for one merchant's risk reserve release on a date: Dr risk reserve for every
     * hold due on that date or earlier / Cr due from merchant for what it repays and Cr available
     * for the rest.
     */
    RESERVE_RELEASE
}
