package plumb.ledger;

/**
 * A settlement line the ledger can't post as given: its payment was never captured, was captured
 * through another PSP or is already settled, or its net differs from the capture's. Posting it
 * would be a guess, so it posts nothing and reconciliation raises the break.
 */
public final class SettlementRejectedException extends LedgerException {

    private static final long serialVersionUID = 1L;

    SettlementRejectedException(String lineId, String reason) {
        super("Settlement line " + lineId + " rejected: " + reason);
    }
}
