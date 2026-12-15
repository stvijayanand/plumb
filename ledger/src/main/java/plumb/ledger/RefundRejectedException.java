package plumb.ledger;

/**
 * A refund the ledger can't post yet: its payment was never captured, or the account where the
 * payment's money is holds less than the refund. Nothing is posted. The second kind is a stopgap:
 * the waterfall and due from merchant (#77) will post it instead of rejecting it (ADR 0006).
 */
public final class RefundRejectedException extends LedgerException {

    private static final long serialVersionUID = 1L;

    RefundRejectedException(String refundId, String reason) {
        super("Refund " + refundId + " rejected: " + reason);
    }
}
