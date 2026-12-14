package plumb.ledger;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * The merchant tier's terms a capture is recorded under, as they stand when it posts. The ledger
 * stores them on the capture record, and they never change after (ADRs 0013 and 0014): a merchant
 * that graduates, or whose escalation level changes, keeps the old terms on earlier captures.
 *
 * @param delayAfterCapture business days from the capture's date to its maturity date, one or
 *     more
 * @param reservePercentage the percentage of the capture's net held back in risk reserve at
 *     settlement, from 0 to 100, at most two decimal places
 */
public record CaptureTerms(int delayAfterCapture, BigDecimal reservePercentage) {

    public CaptureTerms {
        Objects.requireNonNull(reservePercentage, "reservePercentage");
        // At least one day, so Friday, Saturday and Sunday captures share a maturity date.
        if (delayAfterCapture < 1) {
            throw new IllegalArgumentException(
                    "delayAfterCapture must be one or more business days: " + delayAfterCapture);
        }
        if (reservePercentage.signum() < 0
                || reservePercentage.compareTo(BigDecimal.valueOf(100)) > 0
                || reservePercentage.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException(
                    "reservePercentage must be 0 to 100 with at most two decimal places: "
                            + reservePercentage);
        }
        // One scale, so equal percentages are equal records and hash the same.
        reservePercentage = reservePercentage.setScale(2);
    }
}
