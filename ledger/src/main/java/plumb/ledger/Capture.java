package plumb.ledger;

import java.time.LocalDate;
import java.util.Objects;

/**
 * A capture the PSP confirmed: a card capture, or an ACH debit that succeeded. Recorded as one
 * posted entry with three pairs of lines (design doc section 4):
 *
 * <ul>
 *   <li>Dr PSP clearing / Cr unsettled for the captured amount
 *   <li>Dr unsettled / Cr platform fee revenue for the platform fee
 *   <li>Dr PSP fee expense / Cr PSP clearing for the PSP fee
 * </ul>
 *
 * <p>Both fees are charged on the captured amount, which for a partial capture is less than the
 * authorized amount. The caller works them out; the ledger records them as given.
 *
 * @param psp the PSP that captured, whose PSP clearing account the capture debits
 * @param amount the captured amount in cents, gross of fees
 * @param platformFee the platform's fee on the captured amount, in cents; may be zero
 * @param pspFee the PSP's fee on the captured amount, in cents, as the PSP reports it; may be zero
 * @param capturedOn the capture's business date on the simulated clock (ADR 0015), which its
 *     maturity date counts from
 * @param terms the merchant tier's delay after capture and reserve percentage
 */
public record Capture(
        String paymentId,
        String merchantId,
        String psp,
        long amount,
        long platformFee,
        long pspFee,
        LocalDate capturedOn,
        CaptureTerms terms) {

    public Capture {
        Objects.requireNonNull(paymentId, "paymentId");
        Objects.requireNonNull(merchantId, "merchantId");
        Objects.requireNonNull(psp, "psp");
        Objects.requireNonNull(capturedOn, "capturedOn");
        Objects.requireNonNull(terms, "terms");
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive cents: " + amount);
        }
        if (platformFee < 0 || pspFee < 0) {
            throw new IllegalArgumentException(
                    "fees must be zero or more cents: " + platformFee + ", " + pspFee);
        }
        if (platformFee > amount) {
            // Unsettled would end below zero: the merchant can't owe a fee it wasn't paid.
            throw new IllegalArgumentException(
                    "platformFee " + platformFee + " is more than the amount " + amount);
        }
    }

    String businessKey() {
        return BusinessKeys.capture(paymentId);
    }

    /** The capture's maturity date: fixed when it posts, never recomputed (ADR 0014). */
    LocalDate maturityDate() {
        return BusinessDays.maturityDate(capturedOn, terms.delayAfterCapture());
    }

    byte[] payloadHash(String method) {
        return Hashing.payloadHash(
                "capture",
                method,
                paymentId,
                merchantId,
                psp,
                amount,
                platformFee,
                pspFee,
                capturedOn,
                terms.delayAfterCapture(),
                terms.reservePercentage());
    }
}
