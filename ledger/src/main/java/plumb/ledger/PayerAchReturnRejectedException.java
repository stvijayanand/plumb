package plumb.ledger;

/**
 * A payer ACH return the ledger can't post: its payment was never captured. Nothing is posted. A
 * return is never rejected for lack of funds: the waterfall and due from merchant cover it (ADR
 * 0006).
 */
public final class PayerAchReturnRejectedException extends LedgerException {

    private static final long serialVersionUID = 1L;

    PayerAchReturnRejectedException(String paymentId, String reason) {
        super("ACH return of payment " + paymentId + " rejected: " + reason);
    }
}
