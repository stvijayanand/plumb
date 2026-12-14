package plumb.ledger;

/**
 * An entry with this id already exists with a different payload: a caller reused a business key
 * for a different event. Like TigerBeetle's {@code exists_with_different_*}, this is a bug to fix,
 * not a retry to absorb (ADR 0004).
 */
public final class EntryConflictException extends LedgerException {

    private static final long serialVersionUID = 1L;

    EntryConflictException(String businessKey) {
        super("Entry " + businessKey + " already exists with a different payload");
    }
}
