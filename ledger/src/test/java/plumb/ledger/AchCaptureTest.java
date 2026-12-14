package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** ACH debit succeeded: a capture with no pending entry (design doc section 4). */
class AchCaptureTest extends LedgerTestBase {

    static final LocalDate WEDNESDAY = LocalDate.parse("2026-12-16");
    static final CaptureTerms ESTABLISHED = new CaptureTerms(2, BigDecimal.ZERO);

    @Test
    void anAchCapturePostsTheSameLinesAsACardCaptureAndClosesNothing() {
        String merchantId = openMerchant();
        String cardPayment = newPaymentId();
        inTransaction(
                () ->
                        ledger.recordAuthorization(
                                new Authorization(
                                        cardPayment,
                                        merchantId,
                                        "psp-b",
                                        100_000,
                                        Instant.parse("2026-12-20T09:00:00Z"))));
        Entry card =
                inTransaction(() -> ledger.recordCapture(capture(cardPayment, merchantId))).entry();

        Recorded ach =
                inTransaction(() -> ledger.recordAchSucceeded(capture(newPaymentId(), merchantId)));

        assertThat(ach.outcome()).isEqualTo(Recorded.Outcome.POSTED);
        assertThat(ach.entry().kind()).isEqualTo(EntryKind.CAPTURE);
        assertThat(ach.entry().lines()).isEqualTo(card.lines());
        assertThat(ach.entry().closedPendingEntry()).isEmpty();
    }

    @Test
    void anAchCaptureGivesTheWorkedPaymentsPostedBalances() {
        String merchantId = openMerchant();
        Balance pspClearing = inTransaction(() -> ledger.balance(Account.pspClearing("psp-b")));
        Balance feeRevenue = inTransaction(() -> ledger.balance(Account.platformFeeRevenue()));

        inTransaction(() -> ledger.recordAchSucceeded(capture(newPaymentId(), merchantId)));

        Balance unsettled = inTransaction(() -> ledger.balance(Account.unsettled(merchantId)));
        assertThat(unsettled.posted()).isEqualTo(96_000);
        assertThat(unsettled.pending()).isZero();
        Balance pspClearingAfter =
                inTransaction(() -> ledger.balance(Account.pspClearing("psp-b")));
        assertThat(pspClearingAfter.posted() - pspClearing.posted()).isEqualTo(97_000);
        assertThat(pspClearingAfter.pending()).isEqualTo(pspClearing.pending());
        assertThat(
                        inTransaction(() -> ledger.balance(Account.platformFeeRevenue())).posted()
                                - feeRevenue.posted())
                .isEqualTo(4_000);
    }

    @Test
    void anAchCaptureAndACardCaptureOfOnePaymentAreDifferentEvents() {
        String merchantId = openMerchant();
        String paymentId = newPaymentId();
        inTransaction(() -> ledger.recordAchSucceeded(capture(paymentId, merchantId)));

        // Same business key, different event: the caller has reused the key.
        inTransaction(
                () ->
                        ledger.recordAuthorization(
                                new Authorization(
                                        paymentId,
                                        merchantId,
                                        "psp-b",
                                        100_000,
                                        Instant.parse("2026-12-20T09:00:00Z"))));
        assertThatThrownBy(
                        () -> inTransaction(() -> ledger.recordCapture(capture(paymentId, merchantId))))
                .isInstanceOf(EntryConflictException.class);
    }

    static Capture capture(String paymentId, String merchantId) {
        return new Capture(
                paymentId, merchantId, "psp-b", 100_000, 4_000, 3_000, WEDNESDAY, ESTABLISHED);
    }
}
