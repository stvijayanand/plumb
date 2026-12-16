package plumb.ledger;

import java.time.LocalDate;

/**
 * Part of a merchant's risk reserve: what settlements held back that is released on one date, 30
 * calendar days after they settled. A merchant's holds sum to its risk reserve balance.
 *
 * @param amount in cents
 */
public record ReserveHold(LocalDate releaseDate, long amount) {}
