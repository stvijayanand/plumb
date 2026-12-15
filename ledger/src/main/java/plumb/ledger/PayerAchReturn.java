package plumb.ledger;

import java.util.Objects;

/**
 * A payer's ACH return of a captured ACH payment: the payer's bank took the money back (design doc
 * section 4, ADR 0006). Recorded as one posted entry, {@code payment:<id>:ach-return}, with the
 * same lines a refund of the same amount would post. Both fees stay.
 *
 * @param paymentId the captured ACH payment that was returned
 * @param amount the returned amount in cents
 */
public record PayerAchReturn(String paymentId, long amount) {

    public PayerAchReturn {
        Objects.requireNonNull(paymentId, "paymentId");
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive cents: " + amount);
        }
    }

    String businessKey() {
        return BusinessKeys.payerAchReturn(paymentId);
    }

    byte[] payloadHash() {
        return Hashing.payloadHash("payer-ach-return", paymentId, amount);
    }
}
