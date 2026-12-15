package plumb.ledger;

/**
 * A batch settlement line with no item detail: no captures and no refunds. The ledger can't tell
 * which merchants' money it settles, so it posts nothing and reconciliation raises the break
 * rather than the ledger posting a guess (design doc section 4).
 */
public final class SettlementWithoutItemDetailException extends SettlementRejectedException {

    private static final long serialVersionUID = 1L;

    SettlementWithoutItemDetailException(String lineId) {
        super(lineId, "it has no item detail");
    }
}
