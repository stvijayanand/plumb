package plumb.ledger;

/** The account doesn't exist: an unknown PSP, or a merchant whose accounts were never opened. */
public final class AccountNotFoundException extends LedgerException {

    private static final long serialVersionUID = 1L;

    AccountNotFoundException(Account account) {
        super("No " + account.type() + " account for " + account.owner());
    }
}
