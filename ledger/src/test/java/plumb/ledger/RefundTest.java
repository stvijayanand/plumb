package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A refund the PSP confirmed (design doc section 4, ADR 0014): Dr the merchant payable account
 * where the payment's money is (unsettled, that payment's maturity bucket in maturing, or
 * available) / Cr PSP clearing. Both fees stay.
 *
 * <p>The worked example: $1,000 ACH payment captured Wednesday, platform fee $40, PSP fee $30, a new
 * merchant (delay after capture 7 business days, 10% reserve).
 */
class RefundTest extends LedgerTestBase {

    static final LocalDate WEDNESDAY = LocalDate.parse("2026-12-16");
    static final LocalDate THURSDAY = LocalDate.parse("2026-12-17");
    /** Wednesday plus 2 business days. */
    static final LocalDate FRIDAY = LocalDate.parse("2026-12-18");
    /** Wednesday plus 7 business days. */
    static final LocalDate MATURITY_DATE = LocalDate.parse("2026-12-25");
    static final CaptureTerms NEW_MERCHANT = new CaptureTerms(7, new BigDecimal("10"));
    static final CaptureTerms ESTABLISHED_MERCHANT = new CaptureTerms(2, BigDecimal.ZERO);

    String merchantId;
    String paymentId;

    @BeforeEach
    void aCapturedPayment() {
        merchantId = openMerchant();
        paymentId = newPaymentId();
        captured(paymentId, NEW_MERCHANT);
    }

    @Test
    void aRefundBeforeSettlementDebitsUnsettled() {
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantId);
        String refundId = newRefundId();

        Recorded recorded = inTransaction(() -> ledger.recordRefund(refund(refundId, 30_000)));

        assertThat(recorded.outcome()).isEqualTo(Recorded.Outcome.POSTED);
        assertThat(recorded.entry().kind()).isEqualTo(EntryKind.REFUND);
        assertThat(recorded.entry().businessKey()).isEqualTo("refund:" + refundId);
        assertThat(recorded.entry().lines())
                .containsExactly(
                        new Line(Account.unsettled(merchantId), Side.DEBIT, 30_000),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 30_000));
        SettlementTest.Balances change =
                SettlementTest.Balances.read(this, merchantId).minus(before);
        assertThat(change.unsettled()).isEqualTo(-30_000);
        assertThat(change.pspClearing()).isEqualTo(-30_000);
        assertThat(change.maturing()).isZero();
        assertThat(change.available()).isZero();
    }

    @Test
    void aRefundWhileMaturingDebitsThatPaymentsBucketAndTheBucketsStillSumToMaturing() {
        settled(paymentId);
        // A payment that matures sooner: its bucket, not the soonest, is the refund's.
        String maturesFriday = newPaymentId();
        captured(maturesFriday, ESTABLISHED_MERCHANT);
        settled(maturesFriday);
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantId);

        Recorded recorded = inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 30_000)));

        assertThat(recorded.entry().lines())
                .containsExactly(
                        new Line(merchant(AccountType.MATURING), Side.DEBIT, 30_000),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 30_000));
        SettlementTest.Balances change =
                SettlementTest.Balances.read(this, merchantId).minus(before);
        assertThat(change.maturing()).isEqualTo(-30_000);
        assertThat(change.unsettled()).isZero();
        assertThat(change.riskReserve()).isZero();
        assertThat(buckets())
                .containsExactly(
                        new MaturityBucket(FRIDAY, 96_000),
                        new MaturityBucket(MATURITY_DATE, 56_400));
        assertThat(buckets().stream().mapToLong(MaturityBucket::amount).sum())
                .isEqualTo(posted(AccountType.MATURING));
    }

    @Test
    void aRefundAfterMaturationDebitsAvailable() {
        settled(paymentId);
        inTransaction(() -> ledger.runMaturation(MATURITY_DATE));
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantId);

        Recorded recorded = inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 30_000)));

        assertThat(recorded.entry().lines())
                .containsExactly(
                        new Line(merchant(AccountType.AVAILABLE), Side.DEBIT, 30_000),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 30_000));
        SettlementTest.Balances change =
                SettlementTest.Balances.read(this, merchantId).minus(before);
        assertThat(change.available()).isEqualTo(-30_000);
        assertThat(change.maturing()).isZero();
        assertThat(change.riskReserve()).isZero();
        assertThat(change.pspClearing()).isEqualTo(-30_000);
    }

    @Test
    void severalPartialRefundsOnOnePaymentEachPost() {
        settled(paymentId);
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantId);

        Recorded first = inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 20_000)));
        Recorded second = inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 30_000)));
        Recorded third = inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 36_400)));

        assertThat(List.of(first, second, third))
                .extracting(Recorded::outcome)
                .containsOnly(Recorded.Outcome.POSTED);
        assertThat(List.of(first, second, third))
                .extracting(r -> r.entry().id())
                .doesNotHaveDuplicates();
        SettlementTest.Balances change =
                SettlementTest.Balances.read(this, merchantId).minus(before);
        assertThat(change.maturing()).isEqualTo(-86_400);
        assertThat(change.pspClearing()).isEqualTo(-86_400);
        assertThat(buckets()).isEmpty();
    }

    @Test
    void refundsLeaveFeeRevenueAndPspFeeExpenseUnchanged() {
        String maturing = newPaymentId();
        captured(maturing, NEW_MERCHANT);
        settled(maturing, THURSDAY);
        String available = newPaymentId();
        captured(available, NEW_MERCHANT);
        settled(available, MATURITY_DATE);
        long feeRevenue = postedPlatform(Account.platformFeeRevenue());
        long pspFeeExpense = postedPlatform(Account.pspFeeExpense());

        for (String payment : List.of(paymentId, maturing, available)) {
            inTransaction(
                    () -> ledger.recordRefund(new Refund(newRefundId(), payment, 30_000)));
        }

        assertThat(postedPlatform(Account.platformFeeRevenue())).isEqualTo(feeRevenue);
        assertThat(postedPlatform(Account.pspFeeExpense())).isEqualTo(pspFeeExpense);
    }

    @Test
    void aReplayedRefundReturnsTheEntryAlreadyPostedAndADifferentAmountIsAConflict() {
        String refundId = newRefundId();
        Recorded first = inTransaction(() -> ledger.recordRefund(refund(refundId, 30_000)));

        Recorded replay = inTransaction(() -> ledger.recordRefund(refund(refundId, 30_000)));

        assertThat(replay.outcome()).isEqualTo(Recorded.Outcome.ALREADY_POSTED);
        assertThat(replay.entry()).isEqualTo(first.entry());
        assertThat(posted(AccountType.UNSETTLED)).isEqualTo(66_000);
        assertThatThrownBy(() -> inTransaction(() -> ledger.recordRefund(refund(refundId, 40_000))))
                .isInstanceOf(EntryConflictException.class);
    }

    @Test
    void aRefundTheAccountCantCoverIsRejectedUntilTheWaterfallExists() {
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantId);

        // Unsettled holds the merchant's net, $960: a full refund needs the waterfall (#77).
        assertThatThrownBy(
                        () -> inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 100_000))))
                .isInstanceOf(RefundRejectedException.class);
        assertThat(SettlementTest.Balances.read(this, merchantId)).isEqualTo(before);
    }

    @Test
    void manyConcurrentDuplicateRefundsLeaveExactlyOneEntryAndCorrectBalances() throws Exception {
        settled(paymentId);
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantId);
        String refundId = newRefundId();
        int callers = 16;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Recorded>> calls = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(callers)) {
            for (int i = 0; i < callers; i++) {
                calls.add(
                        pool.submit(
                                () -> {
                                    start.await();
                                    return inTransaction(
                                            () -> ledger.recordRefund(refund(refundId, 30_000)));
                                }));
            }
            start.countDown();
            List<Recorded> results = new ArrayList<>();
            for (Future<Recorded> call : calls) {
                results.add(call.get());
            }

            assertThat(results).filteredOn(r -> r.outcome() == Recorded.Outcome.POSTED).hasSize(1);
            assertThat(results)
                    .extracting(Recorded::outcome)
                    .containsOnly(Recorded.Outcome.POSTED, Recorded.Outcome.ALREADY_POSTED);
            assertThat(results).extracting(r -> r.entry().id()).containsOnly(results.get(0).entry().id());
        }
        SettlementTest.Balances change =
                SettlementTest.Balances.read(this, merchantId).minus(before);
        assertThat(change.maturing()).isEqualTo(-30_000);
        assertThat(change.pspClearing()).isEqualTo(-30_000);
        assertThat(buckets()).containsExactly(new MaturityBucket(MATURITY_DATE, 56_400));
    }

    private long postedPlatform(Account account) {
        return inTransaction(() -> ledger.balance(account).posted());
    }

    private void captured(String paymentId, CaptureTerms terms) {
        inTransaction(
                () ->
                        ledger.recordAchSucceeded(
                                new Capture(
                                        paymentId, merchantId, "psp-a", 100_000, 4_000, 3_000,
                                        WEDNESDAY, terms)));
    }

    private void settled(String paymentId) {
        settled(paymentId, THURSDAY);
    }

    private void settled(String paymentId, LocalDate settledOn) {
        inTransaction(
                () ->
                        ledger.recordSettlementLine(
                                new SettlementLine(
                                        SettlementTest.newLineId(), "psp-a", paymentId, 97_000,
                                        settledOn)));
    }

    private List<MaturityBucket> buckets() {
        return inTransaction(() -> ledger.maturityBuckets(merchantId));
    }

    private long posted(AccountType type) {
        return inTransaction(() -> ledger.balance(merchant(type)).posted());
    }

    private Account merchant(AccountType type) {
        return Account.merchant(merchantId, type);
    }

    private Refund refund(String refundId, long amount) {
        return new Refund(refundId, paymentId, amount);
    }

    static String newRefundId() {
        return "refund-" + UUID.randomUUID();
    }
}
