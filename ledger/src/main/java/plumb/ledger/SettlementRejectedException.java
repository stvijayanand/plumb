package plumb.ledger;

/**
 * A settlement line the ledger can't post as given: a payment it settles was never captured, was
 * captured through another PSP or is already settled, a refund it nets was never recorded, its net
 * differs from its items', or it has no item detail at all ({@link
 * SettlementWithoutItemDetailException}). Posting it would be a guess, so it posts nothing and
 * reconciliation raises the break.
 */
public sealed class SettlementRejectedException extends LedgerException
        permits SettlementWithoutItemDetailException {

    private static final long serialVersionUID = 1L;

    SettlementRejectedException(String lineId, String reason) {
        super("Settlement line " + lineId + " rejected: " + reason);
    }
}
