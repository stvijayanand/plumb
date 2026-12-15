package plumb.ledger;

/**
 * A refund the ledger can't post: its payment was never captured. Nothing is posted. A refund is
 * never rejected for lack of funds: the waterfall and due from merchant cover it (ADR 0006).
 */
public final class RefundRejectedException extends LedgerException {

    private static final long serialVersionUID = 1L;

    RefundRejectedException(String refundId, String reason) {
        super("Refund " + refundId + " rejected: " + reason);
    }
}
