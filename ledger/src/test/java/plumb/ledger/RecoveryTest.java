package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Recovery of due from merchant from a settlement (ADRs 0006 and 0014): the settlement credit
 * repays what the merchant owes before anything reaches risk reserve or maturing, with Dr
 * operating cash / Cr FBO cash for the amount repaid.
 *
 * <p>The worked example: $1,000 ACH payments captured Wednesday, platform fee $40, PSP fee $30, a
 * new merchant (delay after capture 7 business days, 10% reserve). The first payment is refunded
 * in full before it settles: its own $960 covers all but $40, which is due from merchant.
 */
class RecoveryTest extends LedgerTestBase {

    static final LocalDate WEDNESDAY = LocalDate.parse("2026-12-16");
    static final LocalDate THURSDAY = LocalDate.parse("2026-12-17");
    /** Wednesday plus 2 business days. */
    static final LocalDate FRIDAY = LocalDate.parse("2026-12-18");
    /** Wednesday plus 7 business days. */
    static final LocalDate MATURITY_DATE = LocalDate.parse("2026-12-25");
    static final CaptureTerms NEW_MERCHANT = new CaptureTerms(7, new BigDecimal("10"));
    static final CaptureTerms ESTABLISHED_MERCHANT = new CaptureTerms(2, BigDecimal.ZERO);

    String merchantId;
    String refunded;
    Refund refund;
    SettlementTest.Balances before;

    @BeforeEach
    void aMerchantThatOwes40() {
        merchantId = openMerchant();
        before = SettlementTest.Balances.read(this, merchantId);
        refunded = captured(NEW_MERCHANT);
        refund = new Refund(RefundTest.newRefundId(), refunded, 100_000);
        inTransaction(() -> ledger.recordRefund(refund));
        assertThat(posted(AccountType.DUE_FROM_MERCHANT)).isEqualTo(4_000);
    }

    @Test
    void aSettlementRepaysDueFromMerchantFirstAndOnlyTheRestReachesRiskReserveAndMaturing() {
        String next = captured(NEW_MERCHANT);
        String lineId = SettlementTest.newLineId();

        // Both captures, net of the refund: 970 + 970 - 1,000.
        List<Recorded> recorded =
                inTransaction(
                        () ->
                                ledger.recordSettlementLine(
                                        new BatchSettlementLine(
                                                lineId, "psp-a", List.of(refunded, next),
                                                List.of(refund), List.of(), 94_000, THURSDAY)));

        // $960 less the $40 owed: holdback is 10% of $920.
        assertThat(recorded.get(1).entry().lines())
                .containsExactly(
                        new Line(merchant(AccountType.UNSETTLED), Side.DEBIT, 96_000),
                        new Line(merchant(AccountType.DUE_FROM_MERCHANT), Side.CREDIT, 4_000),
                        new Line(merchant(AccountType.RISK_RESERVE), Side.CREDIT, 9_200),
                        new Line(merchant(AccountType.MATURING), Side.CREDIT, 82_800),
                        new Line(Account.operatingCash(), Side.DEBIT, 4_000),
                        new Line(Account.fboCash(), Side.CREDIT, 4_000));
        assertThat(posted(AccountType.DUE_FROM_MERCHANT)).isZero();
        assertThat(buckets()).containsExactly(new MaturityBucket(MATURITY_DATE, 82_800));
        assertFboIdentity();
    }

    @Test
    void aSettlementSmallerThanWhatIsOwedRepaysAllOfItAndHoldsNothingBack() {
        // Another $1,040 owed: a $1,000 refund of a payment whose $960 is in unsettled.
        String refundedAgain = captured(NEW_MERCHANT);
        Refund another = new Refund(RefundTest.newRefundId(), refundedAgain, 200_000);
        inTransaction(() -> ledger.recordRefund(another));
        assertThat(posted(AccountType.DUE_FROM_MERCHANT)).isEqualTo(4_000 + 104_000);
        String next = captured(NEW_MERCHANT);

        List<Recorded> recorded =
                inTransaction(
                        () ->
                                ledger.recordSettlementLine(
                                        new BatchSettlementLine(
                                                SettlementTest.newLineId(), "psp-a",
                                                List.of(refunded, refundedAgain, next),
                                                List.of(refund, another), List.of(), -9_000, THURSDAY)));

        assertThat(recorded.get(1).entry().lines())
                .containsExactly(
                        new Line(merchant(AccountType.UNSETTLED), Side.DEBIT, 96_000),
                        new Line(merchant(AccountType.DUE_FROM_MERCHANT), Side.CREDIT, 96_000),
                        new Line(Account.operatingCash(), Side.DEBIT, 96_000),
                        new Line(Account.fboCash(), Side.CREDIT, 96_000));
        assertThat(posted(AccountType.DUE_FROM_MERCHANT)).isEqualTo(12_000);
        assertThat(posted(AccountType.RISK_RESERVE)).isZero();
        assertThat(buckets()).isEmpty();
        assertFboIdentity();
    }

    @Test
    void theRepaymentComesOutOfTheCaptureClosestToPayoutFirst() {
        // Matures Friday with no reserve, ahead of a new merchant's capture with 10%.
        String maturesLater = captured(NEW_MERCHANT);
        String maturesFriday = captured(ESTABLISHED_MERCHANT);

        List<Recorded> recorded =
                inTransaction(
                        () ->
                                ledger.recordSettlementLine(
                                        new BatchSettlementLine(
                                                SettlementTest.newLineId(), "psp-a",
                                                List.of(refunded, maturesLater, maturesFriday),
                                                List.of(refund), List.of(), 191_000, THURSDAY)));

        // Friday's capture repays the $40; the other's whole $960 is held back at 10%.
        assertThat(recorded.get(1).entry().lines())
                .containsExactly(
                        new Line(merchant(AccountType.UNSETTLED), Side.DEBIT, 192_000),
                        new Line(merchant(AccountType.DUE_FROM_MERCHANT), Side.CREDIT, 4_000),
                        new Line(merchant(AccountType.RISK_RESERVE), Side.CREDIT, 9_600),
                        new Line(merchant(AccountType.MATURING), Side.CREDIT, 178_400),
                        new Line(Account.operatingCash(), Side.DEBIT, 4_000),
                        new Line(Account.fboCash(), Side.CREDIT, 4_000));
        assertThat(buckets())
                .containsExactly(
                        new MaturityBucket(FRIDAY, 92_000),
                        new MaturityBucket(MATURITY_DATE, 86_400));
        assertFboIdentity();
    }

    /** FBO cash = available + maturing + risk reserve + payouts in transit, for this merchant. */
    void assertFboIdentity() {
        SettlementTest.Balances change =
                SettlementTest.Balances.read(this, merchantId).minus(before);
        assertThat(change.fboCash())
                .isEqualTo(
                        change.available()
                                + change.maturing()
                                + change.riskReserve()
                                + change.payoutsInTransit());
    }

    String captured(CaptureTerms terms) {
        String paymentId = newPaymentId();
        inTransaction(
                () ->
                        ledger.recordAchSucceeded(
                                new Capture(
                                        paymentId, merchantId, "psp-a", 100_000, 4_000, 3_000,
                                        WEDNESDAY, terms)));
        return paymentId;
    }

    List<MaturityBucket> buckets() {
        return inTransaction(() -> ledger.maturityBuckets(merchantId));
    }

    long posted(AccountType type) {
        return inTransaction(() -> ledger.balance(merchant(type)).posted());
    }

    Account merchant(AccountType type) {
        return Account.merchant(merchantId, type);
    }
}
