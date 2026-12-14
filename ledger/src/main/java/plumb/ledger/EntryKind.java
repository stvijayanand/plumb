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
    VOID
}
