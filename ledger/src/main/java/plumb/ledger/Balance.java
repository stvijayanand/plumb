package plumb.ledger;

/**
 * An account's balance, in cents: its posted totals, and the pending totals of its open
 * authorization holds. {@link #posted()} and {@link #pending()} read the totals the way the chart of
 * accounts defines the account: credits minus debits for a credit-normal account, debits minus
 * credits for a debit-normal one.
 */
public record Balance(
        Account account,
        long postedDebits,
        long postedCredits,
        long pendingDebits,
        long pendingCredits) {

    /** The posted balance, the only one balance limits apply to. */
    public long posted() {
        return signed(postedDebits, postedCredits);
    }

    /** The balance of open authorization holds. Counts toward nothing a merchant can be paid. */
    public long pending() {
        return signed(pendingDebits, pendingCredits);
    }

    private long signed(long debits, long credits) {
        return account.type().normalSide() == Side.DEBIT ? debits - credits : credits - debits;
    }
}
