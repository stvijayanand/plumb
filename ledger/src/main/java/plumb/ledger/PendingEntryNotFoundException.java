package plumb.ledger;

/** There is no pending entry to close: the payment's authorization was never recorded. */
public final class PendingEntryNotFoundException extends LedgerException {

    private static final long serialVersionUID = 1L;

    PendingEntryNotFoundException(String businessKey) {
        super("No pending entry " + businessKey);
    }
}
