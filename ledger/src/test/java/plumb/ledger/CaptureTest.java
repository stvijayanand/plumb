package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Card capture: one posted entry that closes the authorization's pending entry, with the capture
 * and both fees (design doc section 4, worked postings: $1,000, platform fee 4%, PSP fee 3%).
 */
class CaptureTest extends LedgerTestBase {

    static final LocalDate WEDNESDAY = LocalDate.parse("2026-12-16");
    static final CaptureTerms NEW_MERCHANT = new CaptureTerms(7, new BigDecimal("10"));

    String merchantId;
    String paymentId;
    Entry authorization;

    @BeforeEach
    void anAuthorizedPayment() {
        merchantId = openMerchant();
        paymentId = newPaymentId();
        authorization =
                inTransaction(
                                () ->
                                        ledger.recordAuthorization(
                                                new Authorization(
                                                        paymentId,
                                                        merchantId,
                                                        "psp-a",
                                                        100_000,
                                                        Instant.parse("2026-12-20T09:00:00Z"))))
                        .entry();
    }

    @Test
    void theWorkedCardPaymentGivesTheDesignDocsBalancesAfterCapture() {
        Balances before = Balances.read(this, merchantId);

        Recorded recorded =
                inTransaction(() -> ledger.recordCapture(capture(100_000, 4_000, 3_000)));

        assertThat(recorded.outcome()).isEqualTo(Recorded.Outcome.POSTED);
        Balances after = Balances.read(this, merchantId);
        assertThat(after.unsettled().posted()).isEqualTo(96_000);
        assertThat(after.unsettled().pending()).isZero();
        assertThat(after.pspClearing().posted() - before.pspClearing().posted()).isEqualTo(97_000);
        assertThat(after.pspClearing().pending() - before.pspClearing().pending())
                .isEqualTo(-100_000);
        assertThat(after.platformFeeRevenue().posted() - before.platformFeeRevenue().posted())
                .isEqualTo(4_000);
        assertThat(after.pspFeeExpense().posted() - before.pspFeeExpense().posted())
                .isEqualTo(3_000);
    }

    @Test
    void theCaptureEntryHasThreePairsOfLinesAndClosesThePendingEntry() {
        Entry entry =
                inTransaction(() -> ledger.recordCapture(capture(100_000, 4_000, 3_000))).entry();

        assertThat(entry.kind()).isEqualTo(EntryKind.CAPTURE);
        assertThat(entry.businessKey()).isEqualTo("payment:" + paymentId + ":capture");
        assertThat(entry.closedPendingEntry()).contains(authorization.id());
        assertThat(entry.expiresAt()).isEmpty();
        assertThat(entry.lines())
                .containsExactly(
                        new Line(Account.pspClearing("psp-a"), Side.DEBIT, 100_000),
                        new Line(Account.unsettled(merchantId), Side.CREDIT, 100_000),
                        new Line(Account.unsettled(merchantId), Side.DEBIT, 4_000),
                        new Line(Account.platformFeeRevenue(), Side.CREDIT, 4_000),
                        new Line(Account.pspFeeExpense(), Side.DEBIT, 3_000),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 3_000));
        assertThat(inTransaction(() -> ledger.entry(entry.id()))).contains(entry);
    }

    @Test
    void aPartialCaptureChargesFeesOnTheCapturedAmountAndClosesThePendingEntry() {
        Balances before = Balances.read(this, merchantId);

        // The design doc's partial capture: $600 of the $1,000 authorized, fees 24 / 18.
        Entry entry =
                inTransaction(() -> ledger.recordCapture(capture(60_000, 2_400, 1_800))).entry();

        assertThat(entry.closedPendingEntry()).contains(authorization.id());
        Balances after = Balances.read(this, merchantId);
        assertThat(after.unsettled().posted()).isEqualTo(57_600);
        assertThat(after.unsettled().pending()).as("the remainder lapses").isZero();
        assertThat(after.pspClearing().posted() - before.pspClearing().posted()).isEqualTo(58_200);
        assertThat(after.pspClearing().pending() - before.pspClearing().pending())
                .isEqualTo(-100_000);
        assertThat(after.platformFeeRevenue().posted() - before.platformFeeRevenue().posted())
                .isEqualTo(2_400);
        assertThat(after.pspFeeExpense().posted() - before.pspFeeExpense().posted())
                .isEqualTo(1_800);
    }

    @Test
    void anOverCaptureIsRejectedAndPostsNothing() {
        assertRejectedAndPostsNothing(capture(100_001, 4_000, 3_000));
    }

    @Test
    void aCaptureForAnotherMerchantIsRejectedAndPostsNothing() {
        String otherMerchant = openMerchant();
        assertRejectedAndPostsNothing(
                new Capture(
                        paymentId, otherMerchant, "psp-a", 100_000, 4_000, 3_000, WEDNESDAY,
                        NEW_MERCHANT));
        assertThat(inTransaction(() -> ledger.balance(Account.unsettled(otherMerchant))).posted())
                .isZero();
    }

    @Test
    void aCaptureThroughAnotherPspIsRejectedAndPostsNothing() {
        Balance pspB = inTransaction(() -> ledger.balance(Account.pspClearing("psp-b")));

        assertRejectedAndPostsNothing(
                new Capture(
                        paymentId, merchantId, "psp-b", 100_000, 4_000, 3_000, WEDNESDAY,
                        NEW_MERCHANT));

        assertThat(inTransaction(() -> ledger.balance(Account.pspClearing("psp-b"))))
                .isEqualTo(pspB);
    }

    @Test
    void aCardCaptureWithNoAuthorizationHasNoPendingEntryToClose() {
        Capture unauthorized =
                new Capture(
                        newPaymentId(), merchantId, "psp-a", 100_000, 4_000, 3_000, WEDNESDAY,
                        NEW_MERCHANT);

        assertThatThrownBy(() -> inTransaction(() -> ledger.recordCapture(unauthorized)))
                .isInstanceOf(PendingEntryNotFoundException.class);
    }

    private void assertRejectedAndPostsNothing(Capture rejected) {
        Balances before = Balances.read(this, merchantId);

        assertThatThrownBy(() -> inTransaction(() -> ledger.recordCapture(rejected)))
                .isInstanceOf(CaptureRejectedException.class);

        Balances after = Balances.read(this, merchantId);
        assertThat(after).isEqualTo(before);
        assertThat(after.unsettled().pending()).as("the hold is still open").isEqualTo(100_000);
        // The capture key is still free: the payment's real capture posts.
        assertThat(inTransaction(() -> ledger.recordCapture(capture(100_000, 4_000, 3_000))).outcome())
                .isEqualTo(Recorded.Outcome.POSTED);
    }

    Capture capture(long amount, long platformFee, long pspFee) {
        return new Capture(
                paymentId, merchantId, "psp-a", amount, platformFee, pspFee, WEDNESDAY, NEW_MERCHANT);
    }

    /** The balances a capture touches, read in one go. */
    record Balances(
            Balance unsettled, Balance pspClearing, Balance platformFeeRevenue, Balance pspFeeExpense) {

        static Balances read(LedgerTestBase test, String merchantId) {
            return test.inTransaction(
                    () ->
                            new Balances(
                                    test.ledger.balance(Account.unsettled(merchantId)),
                                    test.ledger.balance(Account.pspClearing("psp-a")),
                                    test.ledger.balance(Account.platformFeeRevenue()),
                                    test.ledger.balance(Account.pspFeeExpense())));
        }
    }
}
