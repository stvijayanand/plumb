package plumb.ledger;

import java.util.Objects;

/** One line of an entry: a debit or credit of one account, in positive cents. */
public record Line(Account account, Side side, long amount) {

    public Line {
        Objects.requireNonNull(account, "account");
        Objects.requireNonNull(side, "side");
        if (amount <= 0) {
            throw new IllegalArgumentException("A line's amount must be positive cents: " + amount);
        }
    }
}
