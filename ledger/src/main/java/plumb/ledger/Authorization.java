package plumb.ledger;

import java.time.Instant;
import java.util.Objects;

/**
 * A card authorization the PSP approved: recorded as a pending entry, Dr PSP clearing / Cr
 * unsettled, for the gross amount (design doc section 4).
 *
 * @param psp the PSP the attempt is pinned to, whose PSP clearing account the hold debits
 * @param amount the authorized amount in cents, gross of fees
 * @param pspAuthorizationExpiresAt when the PSP says the authorization expires
 */
public record Authorization(
        String paymentId,
        String merchantId,
        String psp,
        long amount,
        Instant pspAuthorizationExpiresAt) {

    public Authorization {
        Objects.requireNonNull(paymentId, "paymentId");
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(psp, "psp");
        Objects.requireNonNull(pspAuthorizationExpiresAt, "pspAuthorizationExpiresAt");
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive cents: " + amount);
        }
    }

    String businessKey() {
        return BusinessKeys.authorization(paymentId);
    }

    byte[] payloadHash() {
        return Hashing.payloadHash(
                "authorization", paymentId, merchantId, psp, amount, pspAuthorizationExpiresAt);
    }
}
