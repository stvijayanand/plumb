package plumb.ledger;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * What the ledger keeps about one capture beside its entry (ADRs 0013 and 0014). The maturity date
 * and reserve percentage are fixed when the capture posts and never change; only the location
 * moves, as settlement and maturation move the capture's money, and while the capture is
 * unsettled, what it still holds there.
 *
 * @param captureEntry the capture's posted entry
 * @param capturedOn the capture's business date, which the maturity date counts from
 * @param maturityDate the business day the capture's funds become eligible for payout
 * @param reservePercentage the percentage of the capture's net its settlement holds back
 * @param location where the capture's money is now
 * @param unsettled what the capture still holds in unsettled, in cents: its amount less the
 *     platform fee, less what refunds and payer ACH returns have taken from it since. Settlement
 *     debits this and holds back its reserve percentage of it; it no longer changes once the
 *     capture settles
 */
public record CaptureRecord(
        String paymentId,
        String merchantId,
        EntryId captureEntry,
        LocalDate capturedOn,
        LocalDate maturityDate,
        BigDecimal reservePercentage,
        Location location,
        long unsettled) {

    /** Which of the merchant's payable accounts holds the capture's money. */
    public enum Location {
        /** Captured, not yet settled by the PSP. */
        UNSETTLED,
        /** Settled, in the maturity bucket for its maturity date. */
        MATURING,
        /** Settled and matured, eligible for payout. */
        AVAILABLE;

        /** The merchant payable account that holds a capture's money at this location. */
        AccountType accountType() {
            return switch (this) {
                case UNSETTLED -> AccountType.UNSETTLED;
                case MATURING -> AccountType.MATURING;
                case AVAILABLE -> AccountType.AVAILABLE;
            };
        }
    }
}
