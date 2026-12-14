package plumb.ledger;

/** A request the ledger refuses. Outcomes a caller must expect come back as results instead. */
public abstract class LedgerException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    LedgerException(String message) {
        super(message);
    }
}
