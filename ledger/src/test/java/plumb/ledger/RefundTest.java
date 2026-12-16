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
    void aRefundLargerThanEverythingTheMerchantHoldsPostsTheRemainderToDueFromMerchant() {
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantId);

        // Unsettled holds the merchant's net, $960, and nothing else holds anything.
        Recorded recorded = inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 100_000)));

        assertThat(recorded.outcome()).isEqualTo(Recorded.Outcome.POSTED);
        assertThat(recorded.entry().lines())
                .containsExactly(
                        new Line(Account.unsettled(merchantId), Side.DEBIT, 96_000),
                        new Line(merchant(AccountType.DUE_FROM_MERCHANT), Side.DEBIT, 4_000),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 100_000),
                        new Line(Account.fboCash(), Side.DEBIT, 4_000),
                        new Line(Account.operatingCash(), Side.CREDIT, 4_000));
        SettlementTest.Balances change =
                SettlementTest.Balances.read(this, merchantId).minus(before);
        assertThat(change.unsettled()).isEqualTo(-96_000);
        assertThat(change.pspClearing()).isEqualTo(-100_000);
        assertThat(change.fboCash()).isEqualTo(4_000);
        assertThat(change.operatingCash()).isEqualTo(-4_000);
        assertThat(posted(AccountType.UNSETTLED)).isZero();
        assertThat(posted(AccountType.DUE_FROM_MERCHANT)).isEqualTo(4_000);
    }

    @Test
    void theBirchExampleTakesTheReserveAndPostsTheRestToDueFromMerchant() {
        // ADR 0006: Birch has been paid out, so available is $0, unsettled $0 and reserve $96.
        // Payouts don't exist yet: a refund of everything in available stands in for one.
        settled(paymentId);
        inTransaction(() -> ledger.runMaturation(MATURITY_DATE));
        inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 86_400)));
        assertThat(posted(AccountType.AVAILABLE)).isZero();
        assertThat(posted(AccountType.UNSETTLED)).isZero();
        assertThat(posted(AccountType.RISK_RESERVE)).isEqualTo(9_600);
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantId);

        Recorded recorded = inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 40_000)));

        assertThat(recorded.entry().lines())
                .containsExactly(
                        new Line(merchant(AccountType.RISK_RESERVE), Side.DEBIT, 9_600),
                        new Line(merchant(AccountType.DUE_FROM_MERCHANT), Side.DEBIT, 30_400),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 40_000),
                        new Line(Account.fboCash(), Side.DEBIT, 30_400),
                        new Line(Account.operatingCash(), Side.CREDIT, 30_400));
        SettlementTest.Balances change =
                SettlementTest.Balances.read(this, merchantId).minus(before);
        assertThat(posted(AccountType.AVAILABLE)).isZero();
        assertThat(posted(AccountType.MATURING)).isZero();
        assertThat(posted(AccountType.UNSETTLED)).isZero();
        assertThat(posted(AccountType.RISK_RESERVE)).isZero();
        assertThat(posted(AccountType.DUE_FROM_MERCHANT)).isEqualTo(30_400);
        assertThat(change.pspClearing()).isEqualTo(-40_000);
        assertThat(change.fboCash()).isEqualTo(30_400);
        assertThat(change.operatingCash()).isEqualTo(-30_400);
    }

    @Test
    void theWaterfallTakesAvailableThenMaturingThenUnsettledThenRiskReserve() {
        settled(paymentId, MATURITY_DATE); // available $864, reserve $96
        String maturesFriday = newPaymentId();
        captured(maturesFriday, ESTABLISHED_MERCHANT);
        settled(maturesFriday); // maturing $960, no reserve
        String unsettled = newPaymentId();
        captured(unsettled, NEW_MERCHANT); // unsettled $960

        // More than the merchant holds in all four: $2,880.
        Recorded recorded = inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 300_000)));

        assertThat(recorded.entry().lines())
                .containsExactly(
                        new Line(merchant(AccountType.AVAILABLE), Side.DEBIT, 86_400),
                        new Line(merchant(AccountType.MATURING), Side.DEBIT, 96_000),
                        new Line(merchant(AccountType.UNSETTLED), Side.DEBIT, 96_000),
                        new Line(merchant(AccountType.RISK_RESERVE), Side.DEBIT, 9_600),
                        new Line(merchant(AccountType.DUE_FROM_MERCHANT), Side.DEBIT, 12_000),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 300_000),
                        new Line(Account.fboCash(), Side.DEBIT, 12_000),
                        new Line(Account.operatingCash(), Side.CREDIT, 12_000));
        assertThat(buckets()).isEmpty();
    }

    @Test
    void anUnsettledPaymentsRefundTakesOnlyItsOwnShareOfUnsettledBeforeTheWaterfall() {
        String settledEarlier = newPaymentId();
        captured(settledEarlier, NEW_MERCHANT);
        settled(settledEarlier, MATURITY_DATE); // available $864
        String alsoUnsettled = newPaymentId();
        captured(alsoUnsettled, NEW_MERCHANT); // its own $960 in unsettled

        Recorded recorded = inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 100_000)));

        // The payment's own $960, then available, before another payment's share of unsettled.
        assertThat(recorded.entry().lines())
                .containsExactly(
                        new Line(merchant(AccountType.UNSETTLED), Side.DEBIT, 96_000),
                        new Line(merchant(AccountType.AVAILABLE), Side.DEBIT, 4_000),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 100_000));
        assertThat(inTransaction(() -> ledger.capture(paymentId)).orElseThrow().unsettled()).isZero();
        assertThat(inTransaction(() -> ledger.capture(alsoUnsettled)).orElseThrow().unsettled())
                .isEqualTo(96_000);
    }

    @Test
    void theWaterfallsUnsettledStepTakesTheOldestCapturesShareFirst() {
        settled(paymentId, MATURITY_DATE); // available $864, reserve $96
        String older = newPaymentId();
        captured(older, NEW_MERCHANT, WEDNESDAY); // $960 in unsettled
        String newer = newPaymentId();
        captured(newer, NEW_MERCHANT, THURSDAY); // $960 in unsettled

        inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 100_000)));

        // $864 from available, then $136 from the oldest capture's share.
        assertThat(inTransaction(() -> ledger.capture(older)).orElseThrow().unsettled())
                .isEqualTo(82_400);
        assertThat(inTransaction(() -> ledger.capture(newer)).orElseThrow().unsettled())
                .isEqualTo(96_000);
        assertThat(posted(AccountType.UNSETTLED)).isEqualTo(82_400 + 96_000);
    }

    @Test
    void aWaterfallDebitOfMaturingTakesFromTheSoonestMaturingBucketFirst() {
        String maturesLater = newPaymentId();
        captured(maturesLater, NEW_MERCHANT);
        settled(maturesLater); // the bucket for the maturity date: $864
        String maturesFriday = newPaymentId();
        captured(maturesFriday, ESTABLISHED_MERCHANT);
        settled(maturesFriday); // Friday's bucket: $960

        // The payment is unsettled, holding $960: the other $40 comes from maturing.
        Recorded recorded = inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 100_000)));

        assertThat(recorded.entry().lines())
                .containsExactly(
                        new Line(Account.unsettled(merchantId), Side.DEBIT, 96_000),
                        new Line(merchant(AccountType.MATURING), Side.DEBIT, 4_000),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 100_000));
        assertThat(buckets())
                .containsExactly(
                        new MaturityBucket(FRIDAY, 92_000),
                        new MaturityBucket(MATURITY_DATE, 86_400));
        assertThat(buckets().stream().mapToLong(MaturityBucket::amount).sum())
                .isEqualTo(posted(AccountType.MATURING));
    }

    @Test
    void aMaturingPaymentsRefundTakesItsOwnBucketThenTheSoonest() {
        settled(paymentId); // its bucket, for the maturity date: $864
        String maturesFriday = newPaymentId();
        captured(maturesFriday, ESTABLISHED_MERCHANT);
        settled(maturesFriday); // Friday's bucket: $960

        Recorded recorded = inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 100_000)));

        assertThat(recorded.entry().lines())
                .containsExactly(
                        new Line(merchant(AccountType.MATURING), Side.DEBIT, 100_000),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 100_000));
        assertThat(buckets()).containsExactly(new MaturityBucket(FRIDAY, 82_400));
        assertThat(posted(AccountType.MATURING)).isEqualTo(82_400);
        assertThat(posted(AccountType.RISK_RESERVE)).isEqualTo(9_600);
    }

    @Test
    void fboCashEqualsTheMerchantsSettledBalancesAfterATopUpOnceThePspNetsTheRefund() {
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantId);
        settled(paymentId); // FBO cash gains $960: maturing $864 and reserve $96

        // Takes the payment's bucket and the reserve, $960; $40 is due from merchant.
        inTransaction(() -> ledger.recordRefund(refund(newRefundId(), 100_000)));

        SettlementTest.Balances change =
                SettlementTest.Balances.read(this, merchantId).minus(before);
        assertThat(posted(AccountType.DUE_FROM_MERCHANT)).isEqualTo(4_000);
        // Until the PSP nets the refund out of a later settlement, FBO cash exceeds the merchant's
        // balances by exactly the refund (design doc section 4): the top-up closes the shortfall.
        long refundAwaitingNetting = 100_000;
        assertThat(change.fboCash() - refundAwaitingNetting)
                .isEqualTo(
                        change.available()
                                + change.maturing()
                                + change.riskReserve()
                                + change.payoutsInTransit())
                .isZero();
    }

    @Test
    void aPayerAchReturnPostsTheSameAsARefundOfTheSameAmount() {
        // Two merchants in the same state: maturing $864, reserve $96.
        settled(paymentId);
        String otherMerchant = openMerchant();
        String otherPayment = newPaymentId();
        captured(otherMerchant, otherPayment, NEW_MERCHANT);
        settled(otherPayment);

        SettlementTest.Balances beforeRefund = SettlementTest.Balances.read(this, otherMerchant);
        Recorded refunded =
                inTransaction(
                        () -> ledger.recordRefund(new Refund(newRefundId(), otherPayment, 100_000)));
        SettlementTest.Balances refundChange =
                SettlementTest.Balances.read(this, otherMerchant).minus(beforeRefund);

        SettlementTest.Balances beforeReturn = SettlementTest.Balances.read(this, merchantId);
        Recorded returned =
                inTransaction(
                        () -> ledger.recordPayerAchReturn(new PayerAchReturn(paymentId, 100_000)));
        SettlementTest.Balances returnChange =
                SettlementTest.Balances.read(this, merchantId).minus(beforeReturn);

        assertThat(returned.outcome()).isEqualTo(Recorded.Outcome.POSTED);
        assertThat(returned.entry().kind()).isEqualTo(EntryKind.PAYER_ACH_RETURN);
        assertThat(returned.entry().businessKey()).isEqualTo("payment:" + paymentId + ":ach-return");
        assertThat(returned.entry().lines())
                .containsExactly(
                        new Line(merchant(AccountType.MATURING), Side.DEBIT, 86_400),
                        new Line(merchant(AccountType.RISK_RESERVE), Side.DEBIT, 9_600),
                        new Line(merchant(AccountType.DUE_FROM_MERCHANT), Side.DEBIT, 4_000),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 100_000),
                        new Line(Account.fboCash(), Side.DEBIT, 4_000),
                        new Line(Account.operatingCash(), Side.CREDIT, 4_000));
        assertThat(returned.entry().lines())
                .containsExactlyElementsOf(
                        refunded.entry().lines().stream()
                                .map(
                                        l ->
                                                l.account().owner().equals(otherMerchant)
                                                        ? new Line(
                                                                merchant(l.account().type()),
                                                                l.side(),
                                                                l.amount())
                                                        : l)
                                .toList());
        assertThat(returnChange).isEqualTo(refundChange);
        assertThat(buckets()).isEmpty();
    }

    @Test
    void aReplayedPayerAchReturnReturnsTheEntryAlreadyPosted() {
        PayerAchReturn achReturn = new PayerAchReturn(paymentId, 100_000);
        Recorded first = inTransaction(() -> ledger.recordPayerAchReturn(achReturn));

        Recorded replay = inTransaction(() -> ledger.recordPayerAchReturn(achReturn));

        assertThat(replay.outcome()).isEqualTo(Recorded.Outcome.ALREADY_POSTED);
        assertThat(replay.entry()).isEqualTo(first.entry());
        assertThat(posted(AccountType.DUE_FROM_MERCHANT)).isEqualTo(4_000);
    }

    @Test
    void aReversalOfAPaymentNeverCapturedIsRejected() {
        String neverCaptured = newPaymentId();

        assertThatThrownBy(
                        () ->
                                inTransaction(
                                        () ->
                                                ledger.recordRefund(
                                                        new Refund(newRefundId(), neverCaptured, 100))))
                .isInstanceOf(RefundRejectedException.class);
        assertThatThrownBy(
                        () ->
                                inTransaction(
                                        () ->
                                                ledger.recordPayerAchReturn(
                                                        new PayerAchReturn(neverCaptured, 100))))
                .isInstanceOf(PayerAchReturnRejectedException.class);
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

    @Test
    void manyConcurrentDuplicatePayerAchReturnsLeaveExactlyOneEntryAndCorrectBalances()
            throws Exception {
        settled(paymentId);
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantId);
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
                                            () ->
                                                    ledger.recordPayerAchReturn(
                                                            new PayerAchReturn(paymentId, 100_000)));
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
        // The worked example's $864 maturing and $96 reserve, and $40 due from merchant.
        SettlementTest.Balances change =
                SettlementTest.Balances.read(this, merchantId).minus(before);
        assertThat(change.maturing()).isEqualTo(-86_400);
        assertThat(change.riskReserve()).isEqualTo(-9_600);
        assertThat(change.pspClearing()).isEqualTo(-100_000);
        assertThat(posted(AccountType.DUE_FROM_MERCHANT)).isEqualTo(4_000);
        assertThat(buckets()).isEmpty();
    }

    private long postedPlatform(Account account) {
        return inTransaction(() -> ledger.balance(account).posted());
    }

    private void captured(String paymentId, CaptureTerms terms) {
        captured(merchantId, paymentId, terms);
    }

    private void captured(String paymentId, CaptureTerms terms, LocalDate capturedOn) {
        captured(merchantId, paymentId, terms, capturedOn);
    }

    private void captured(String merchantId, String paymentId, CaptureTerms terms) {
        captured(merchantId, paymentId, terms, WEDNESDAY);
    }

    private void captured(
            String merchantId, String paymentId, CaptureTerms terms, LocalDate capturedOn) {
        inTransaction(
                () ->
                        ledger.recordAchSucceeded(
                                new Capture(
                                        paymentId, merchantId, "psp-a", 100_000, 4_000, 3_000,
                                        capturedOn, terms)));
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
