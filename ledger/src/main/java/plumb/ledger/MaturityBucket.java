package plumb.ledger;

import java.time.LocalDate;

/**
 * Part of a merchant's maturing balance: what settled for captures with one maturity date (ADR
 * 0014). A merchant's buckets sum to its maturing balance.
 *
 * @param amount in cents
 */
public record MaturityBucket(LocalDate maturityDate, long amount) {}
