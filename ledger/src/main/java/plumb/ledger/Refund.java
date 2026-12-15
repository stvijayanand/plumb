package plumb.ledger;

import java.util.Objects;

/**
 * A refund the PSP confirmed, full or partial; a payment may have several (design doc section 4).
 * Recorded as one posted entry, {@code refund:<refund id>}: Dr the merchant payable account where
 * the payment's money is / Cr PSP clearing, for the refunded amount. Both fees stay: the platform
 * fee and the PSP fee are never reversed.
 *
 * @param refundId the refund record's id, unique across payments
 * @param paymentId the captured payment the refund is against
 * @param amount the refunded amount in cents
 */
public record Refund(String refundId, String paymentId, long amount) {

    public Refund {
        Objects.requireNonNull(refundId, "refundId");
        Objects.requireNonNull(paymentId, "paymentId");
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive cents: " + amount);
        }
    }

    String businessKey() {
        return BusinessKeys.refund(refundId);
    }

    byte[] payloadHash() {
        return Hashing.payloadHash("refund", refundId, paymentId, amount);
    }
}
