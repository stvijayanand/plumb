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
 * A PSP settlement line that covers a batch: several captures, possibly for several merchants, net
 * of PSP fees and refunds (design doc section 4, ADR 0014). One entry for the line and the margin
 * sweep, then one entry per merchant in the line.
 *
 * <p>Merchant A is new (delay after capture 7 business days, 10% reserve): $1,000 (platform fee
 * $40, PSP fee $30) and $500 ($20, $15). Merchant B is established (2 business days, no reserve):
 * $2,000 ($80, $60). All three are ACH captures on Wednesday, settled in one line on Thursday.
 */
class BatchSettlementTest extends LedgerTestBase {

    static final LocalDate WEDNESDAY = LocalDate.parse("2026-12-16");
    static final LocalDate THURSDAY = LocalDate.parse("2026-12-17");
    /** Wednesday plus 2 business days. */
    static final LocalDate FRIDAY = LocalDate.parse("2026-12-18");
    /** Wednesday plus 7 business days. */
    static final LocalDate NEW_MERCHANTS_MATURITY_DATE = LocalDate.parse("2026-12-25");
    static final CaptureTerms NEW_MERCHANT = new CaptureTerms(7, new BigDecimal("10"));
    static final CaptureTerms ESTABLISHED_MERCHANT = new CaptureTerms(2, BigDecimal.ZERO);

    String merchantA;
    String merchantB;
    String a1000;
    String a500;
    String b2000;
    SettlementTest.Balances beforeA;
    SettlementTest.Balances beforeB;

    @BeforeEach
    void threeCaptures() {
        merchantA = openMerchant();
        merchantB = openMerchant();
        a1000 = captured(merchantA, 100_000, 4_000, 3_000, NEW_MERCHANT);
        a500 = captured(merchantA, 50_000, 2_000, 1_500, NEW_MERCHANT);
        b2000 = captured(merchantB, 200_000, 8_000, 6_000, ESTABLISHED_MERCHANT);
        beforeA = SettlementTest.Balances.read(this, merchantA);
        beforeB = SettlementTest.Balances.read(this, merchantB);
    }

    @Test
    void aBatchAcrossTwoMerchantsPostsOneLineEntryAndOneEntryPerMerchant() {
        String lineId = SettlementTest.newLineId();
        BatchSettlementLine line =
                new BatchSettlementLine(
                        lineId, "psp-a", List.of(a1000, a500, b2000), List.of(), List.of(), 339_500, THURSDAY);

        List<Recorded> recorded = inTransaction(() -> ledger.recordSettlementLine(line));

        assertThat(recorded).extracting(Recorded::outcome).containsOnly(Recorded.Outcome.POSTED);
        assertThat(recorded)
                .extracting(r -> r.entry().businessKey())
                .containsExactlyInAnyOrder(
                        "settlement:" + lineId,
                        "settlement:" + lineId + ":" + merchantA,
                        "settlement:" + lineId + ":" + merchantB);
        assertThat(recorded.get(0).entry().lines())
                .containsExactly(
                        new Line(Account.fboCash(), Side.DEBIT, 339_500),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 339_500),
                        new Line(Account.operatingCash(), Side.DEBIT, 3_500),
                        new Line(Account.fboCash(), Side.CREDIT, 3_500));
        assertThat(entryFor(recorded, merchantA).lines())
                .containsExactly(
                        new Line(Account.unsettled(merchantA), Side.DEBIT, 144_000),
                        new Line(Account.merchant(merchantA, AccountType.RISK_RESERVE), Side.CREDIT, 14_400),
                        new Line(Account.merchant(merchantA, AccountType.MATURING), Side.CREDIT, 129_600));
        assertThat(entryFor(recorded, merchantB).lines())
                .containsExactly(
                        new Line(Account.unsettled(merchantB), Side.DEBIT, 192_000),
                        new Line(Account.merchant(merchantB, AccountType.MATURING), Side.CREDIT, 192_000));

        SettlementTest.Balances changeA = SettlementTest.Balances.read(this, merchantA).minus(beforeA);
        SettlementTest.Balances changeB = SettlementTest.Balances.read(this, merchantB).minus(beforeB);
        // FBO cash, operating cash and PSP clearing are platform accounts: both reads see the line.
        assertThat(changeA.fboCash()).isEqualTo(336_000);
        assertThat(changeA.operatingCash()).isEqualTo(3_500);
        assertThat(changeA.pspClearing()).isEqualTo(-339_500);
        assertThat(changeA.unsettled()).isEqualTo(-144_000);
        assertThat(changeA.riskReserve()).isEqualTo(14_400);
        assertThat(changeA.maturing()).isEqualTo(129_600);
        assertThat(changeB.unsettled()).isEqualTo(-192_000);
        assertThat(changeB.riskReserve()).isZero();
        assertThat(changeB.maturing()).isEqualTo(192_000);
        assertThat(inTransaction(() -> ledger.maturityBuckets(merchantA)))
                .containsExactly(new MaturityBucket(NEW_MERCHANTS_MATURITY_DATE, 129_600));
        assertThat(inTransaction(() -> ledger.maturityBuckets(merchantB)))
                .containsExactly(new MaturityBucket(FRIDAY, 192_000));
        for (String paymentId : List.of(a1000, a500, b2000)) {
            assertThat(inTransaction(() -> ledger.capture(paymentId)).orElseThrow().location())
                    .isEqualTo(CaptureRecord.Location.MATURING);
        }
    }

    @Test
    void aSameBatchRefundReducesItsPaymentsHoldback() {
        Refund refund = refunded(a1000, 30_000);

        List<Recorded> recorded =
                inTransaction(
                        () ->
                                ledger.recordSettlementLine(
                                        batch(List.of(a1000, a500, b2000), List.of(refund), 309_500)));

        // $1,000 less the $40 fee less the $300 refund is $660: $66 held back. $500's is $48.
        assertThat(entryFor(recorded, merchantA).lines())
                .containsExactly(
                        new Line(Account.unsettled(merchantA), Side.DEBIT, 114_000),
                        new Line(Account.merchant(merchantA, AccountType.RISK_RESERVE), Side.CREDIT, 11_400),
                        new Line(Account.merchant(merchantA, AccountType.MATURING), Side.CREDIT, 102_600));
        SettlementTest.Balances changeA = SettlementTest.Balances.read(this, merchantA).minus(beforeA);
        assertThat(changeA.unsettled()).isEqualTo(-144_000);
        assertThat(changeA.pspClearing()).isEqualTo(-339_500);
        assertThat(changeA.fboCash()).isEqualTo(306_000);
        assertThat(changeA.fboCash())
                .isEqualTo(
                        changeA.riskReserve()
                                + changeA.maturing()
                                + SettlementTest.Balances.read(this, merchantB).minus(beforeB).maturing());
        assertThat(inTransaction(() -> ledger.maturityBuckets(merchantA)))
                .containsExactly(new MaturityBucket(NEW_MERCHANTS_MATURITY_DATE, 102_600));
    }

    @Test
    void aSameBatchRefundLargerThanWhatItsPaymentPutInHoldsNothingBackAndNeverGoesBelowZero() {
        // A full refund of $1,000 takes the payment's $960 and, through the waterfall, $40 of the
        // $500 capture's share of unsettled.
        Refund refund = refunded(a1000, 100_000);
        assertThat(inTransaction(() -> ledger.capture(a1000)).orElseThrow().unsettled()).isZero();
        assertThat(inTransaction(() -> ledger.capture(a500)).orElseThrow().unsettled())
                .isEqualTo(44_000);

        List<Recorded> recorded =
                inTransaction(
                        () ->
                                ledger.recordSettlementLine(
                                        batch(List.of(a1000, a500, b2000), List.of(refund), 239_500)));

        // Only the $500 capture holds back: 10% of the $440 it still holds.
        assertThat(entryFor(recorded, merchantA).lines())
                .containsExactly(
                        new Line(Account.unsettled(merchantA), Side.DEBIT, 44_000),
                        new Line(Account.merchant(merchantA, AccountType.RISK_RESERVE), Side.CREDIT, 4_400),
                        new Line(Account.merchant(merchantA, AccountType.MATURING), Side.CREDIT, 39_600));
        SettlementTest.Balances changeA = SettlementTest.Balances.read(this, merchantA).minus(beforeA);
        assertThat(changeA.unsettled()).isEqualTo(-144_000);
        assertThat(changeA.riskReserve()).isEqualTo(4_400);
        assertThat(changeA.fboCash()).isEqualTo(236_000);
        assertThat(inTransaction(() -> ledger.maturityBuckets(merchantA)))
                .containsExactly(new MaturityBucket(NEW_MERCHANTS_MATURITY_DATE, 39_600));
    }

    @Test
    void aSameBatchPayerAchReturnLowersItsPaymentsHoldbackAsARefundOfTheSameAmountDoes() {
        // As for the full refund above: the return takes the payment's $960 and, through the
        // waterfall, $40 of the $500 capture's share of unsettled.
        PayerAchReturn achReturn = returned(a1000, 100_000);

        List<Recorded> recorded =
                inTransaction(
                        () ->
                                ledger.recordSettlementLine(
                                        batch(
                                                List.of(a1000, a500, b2000),
                                                List.of(),
                                                List.of(achReturn),
                                                239_500)));

        assertThat(recorded).extracting(Recorded::outcome).containsOnly(Recorded.Outcome.POSTED);
        assertThat(recorded.get(0).entry().lines())
                .containsExactly(
                        new Line(Account.fboCash(), Side.DEBIT, 239_500),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 239_500),
                        new Line(Account.operatingCash(), Side.DEBIT, 3_500),
                        new Line(Account.fboCash(), Side.CREDIT, 3_500));
        // Only the $500 capture holds back: 10% of the $440 it still holds.
        assertThat(entryFor(recorded, merchantA).lines())
                .containsExactly(
                        new Line(Account.unsettled(merchantA), Side.DEBIT, 44_000),
                        new Line(Account.merchant(merchantA, AccountType.RISK_RESERVE), Side.CREDIT, 4_400),
                        new Line(Account.merchant(merchantA, AccountType.MATURING), Side.CREDIT, 39_600));
        SettlementTest.Balances changeA = SettlementTest.Balances.read(this, merchantA).minus(beforeA);
        SettlementTest.Balances changeB = SettlementTest.Balances.read(this, merchantB).minus(beforeB);
        assertThat(changeA.unsettled()).isEqualTo(-144_000);
        assertThat(changeA.pspClearing()).isEqualTo(-339_500);
        assertThat(changeA.riskReserve()).isEqualTo(4_400);
        assertThat(changeA.fboCash()).isEqualTo(236_000);
        // The FBO identity: once the return is netted, FBO cash is what the merchants hold.
        assertThat(changeA.fboCash())
                .isEqualTo(changeA.riskReserve() + changeA.maturing() + changeB.maturing());
        assertThat(inTransaction(() -> ledger.maturityBuckets(merchantA)))
                .containsExactly(new MaturityBucket(NEW_MERCHANTS_MATURITY_DATE, 39_600));
    }

    @Test
    void aBatchNettingAPayerAchReturnTheLedgerNeverRecordedIsRejectedAndPostsNothing() {
        returned(a1000, 100_000);
        SettlementTest.Balances beforeLineA = SettlementTest.Balances.read(this, merchantA);
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantB);
        // A return is keyed by its payment, so one "recorded for another payment" is a return the
        // ledger never recorded for the payment the line names.
        record NotRecorded(PayerAchReturn achReturn, String why) {}
        for (NotRecorded notRecorded :
                List.of(
                        new NotRecorded(new PayerAchReturn(a500, 100_000), "was never recorded"),
                        new NotRecorded(
                                new PayerAchReturn(a1000, 30_000),
                                "was recorded for another payment or amount"))) {
            PayerAchReturn achReturn = notRecorded.achReturn();
            BatchSettlementLine line =
                    batch(
                            List.of(a1000, a500, b2000),
                            List.of(),
                            List.of(achReturn),
                            339_500 - achReturn.amount());

            assertThatThrownBy(() -> inTransaction(() -> ledger.recordSettlementLine(line)))
                    .isInstanceOf(SettlementRejectedException.class)
                    .isNotInstanceOf(SettlementWithoutItemDetailException.class)
                    .hasMessageContaining(notRecorded.why());

            assertThat(inTransaction(() -> ledger.entry(EntryId.forBusinessKey("settlement:" + line.lineId()))))
                    .isEmpty();
        }
        assertThat(SettlementTest.Balances.read(this, merchantA)).isEqualTo(beforeLineA);
        assertThat(SettlementTest.Balances.read(this, merchantB)).isEqualTo(before);
        for (String paymentId : List.of(a1000, a500, b2000)) {
            assertThat(inTransaction(() -> ledger.capture(paymentId)).orElseThrow().location())
                    .isEqualTo(CaptureRecord.Location.UNSETTLED);
        }
    }

    @Test
    void aBatchNettingOnlyAPayerAchReturnTakesItOutOfTheFboAccount() {
        inTransaction(
                () ->
                        ledger.recordSettlementLine(
                                new SettlementLine(
                                        SettlementTest.newLineId(), "psp-a", b2000, 194_000, THURSDAY)));
        PayerAchReturn achReturn = returned(b2000, 200_000);
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantB);

        List<Recorded> recorded =
                inTransaction(
                        () ->
                                ledger.recordSettlementLine(
                                        batch(List.of(), List.of(), List.of(achReturn), -200_000)));

        assertThat(recorded).hasSize(1);
        assertThat(recorded.get(0).entry().lines())
                .containsExactly(
                        new Line(Account.pspClearing("psp-a"), Side.DEBIT, 200_000),
                        new Line(Account.fboCash(), Side.CREDIT, 200_000));
        SettlementTest.Balances change = SettlementTest.Balances.read(this, merchantB).minus(before);
        assertThat(change.fboCash()).isEqualTo(-200_000);
        assertThat(change.maturing()).isZero();
    }

    @Test
    void aSameBatchRefundThatRanTheWaterfallIsNotChargedAgainstTheLinesOtherCaptures() {
        String merchant = openMerchant();
        String refundedFirst = captured(merchant, 100_000, 4_000, 3_000, NEW_MERCHANT);
        // The full refund takes the payment's $960 from unsettled and $40 from due from merchant.
        Refund refund = refunded(refundedFirst, 100_000);
        String capturedLater = captured(merchant, 100_000, 4_000, 3_000, NEW_MERCHANT);
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchant);

        List<Recorded> recorded =
                inTransaction(
                        () ->
                                ledger.recordSettlementLine(
                                        batch(List.of(refundedFirst, capturedLater), List.of(refund), 94_000)));

        // Only the later capture still has money in unsettled: $960. It repays the $40 owed
        // (#78), and $92 of the rest is held back.
        assertThat(entryFor(recorded, merchant).lines())
                .containsExactly(
                        new Line(Account.unsettled(merchant), Side.DEBIT, 96_000),
                        new Line(Account.merchant(merchant, AccountType.DUE_FROM_MERCHANT), Side.CREDIT, 4_000),
                        new Line(Account.merchant(merchant, AccountType.RISK_RESERVE), Side.CREDIT, 9_200),
                        new Line(Account.merchant(merchant, AccountType.MATURING), Side.CREDIT, 82_800),
                        new Line(Account.operatingCash(), Side.DEBIT, 4_000),
                        new Line(Account.fboCash(), Side.CREDIT, 4_000));
        assertThat(inTransaction(() -> ledger.balance(Account.unsettled(merchant))).posted()).isZero();
        assertThat(
                        inTransaction(
                                        () ->
                                                ledger.balance(
                                                        Account.merchant(merchant, AccountType.DUE_FROM_MERCHANT)))
                                .posted())
                .isZero();
        SettlementTest.Balances change = SettlementTest.Balances.read(this, merchant).minus(before);
        assertThat(change.riskReserve()).isEqualTo(9_200);
        assertThat(change.maturing()).isEqualTo(82_800);
    }

    @Test
    void aCaptureSettledAfterAnEarlierLineNettedItsRefundDebitsOnlyWhatItStillHolds() {
        Refund refund = refunded(a1000, 30_000);
        inTransaction(() -> ledger.recordSettlementLine(batch(List.of(), List.of(refund), -30_000)));
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantA);

        List<Recorded> recorded =
                inTransaction(() -> ledger.recordSettlementLine(batch(List.of(a1000), List.of(), 97_000)));

        // $1,000 less the $40 fee less the $300 refund leaves $660 in unsettled: $66 held back.
        assertThat(entryFor(recorded, merchantA).lines())
                .containsExactly(
                        new Line(Account.unsettled(merchantA), Side.DEBIT, 66_000),
                        new Line(Account.merchant(merchantA, AccountType.RISK_RESERVE), Side.CREDIT, 6_600),
                        new Line(Account.merchant(merchantA, AccountType.MATURING), Side.CREDIT, 59_400));
        assertThat(SettlementTest.Balances.read(this, merchantA).minus(before).unsettled())
                .isEqualTo(-66_000);
    }

    @Test
    void aBatchWithANegativeNetFlipsTheFboLine() {
        inTransaction(
                () ->
                        ledger.recordSettlementLine(
                                new SettlementLine(
                                        SettlementTest.newLineId(), "psp-a", a1000, 97_000, THURSDAY)));
        Refund refund = refunded(a1000, 60_000);
        SettlementTest.Balances before = SettlementTest.Balances.read(this, merchantA);

        List<Recorded> recorded =
                inTransaction(
                        () ->
                                ledger.recordSettlementLine(
                                        batch(List.of(a500), List.of(refund), -11_500)));

        assertThat(recorded.get(0).entry().lines())
                .containsExactly(
                        new Line(Account.pspClearing("psp-a"), Side.DEBIT, 11_500),
                        new Line(Account.fboCash(), Side.CREDIT, 11_500),
                        new Line(Account.operatingCash(), Side.DEBIT, 500),
                        new Line(Account.fboCash(), Side.CREDIT, 500));
        SettlementTest.Balances change = SettlementTest.Balances.read(this, merchantA).minus(before);
        assertThat(change.fboCash()).isEqualTo(-12_000);
        assertThat(change.pspClearing()).isEqualTo(11_500);
        assertThat(change.riskReserve()).isEqualTo(4_800);
        assertThat(change.maturing()).isEqualTo(43_200);
        // The refund's own entry took the $600 from maturing; the line only nets it.
        SettlementTest.Balances all = SettlementTest.Balances.read(this, merchantA).minus(beforeA);
        assertThat(all.riskReserve() + all.maturing() + all.available()).isEqualTo(84_000);
    }

    @Test
    void aBatchLineWithoutItemDetailIsRejectedWithADistinctErrorAndPostsNothing() {
        BatchSettlementLine line = batch(List.of(), List.of(), 339_500);

        assertThatThrownBy(() -> inTransaction(() -> ledger.recordSettlementLine(line)))
                .isInstanceOf(SettlementWithoutItemDetailException.class);

        assertThat(SettlementTest.Balances.read(this, merchantA)).isEqualTo(beforeA);
        assertThat(inTransaction(() -> ledger.entry(EntryId.forBusinessKey("settlement:" + line.lineId()))))
                .isEmpty();
    }

    @Test
    void aBatchNettingARefundTheLedgerNeverRecordedIsRejectedAndPostsNothing() {
        Refund neverRecorded = new Refund("refund-" + UUID.randomUUID(), a1000, 30_000);

        assertThatThrownBy(
                        () ->
                                inTransaction(
                                        () ->
                                                ledger.recordSettlementLine(
                                                        batch(
                                                                List.of(a1000, a500, b2000),
                                                                List.of(neverRecorded),
                                                                309_500))))
                .isInstanceOf(SettlementRejectedException.class)
                .isNotInstanceOf(SettlementWithoutItemDetailException.class);

        assertThat(SettlementTest.Balances.read(this, merchantA)).isEqualTo(beforeA);
        assertThat(inTransaction(() -> ledger.capture(a1000)).orElseThrow().location())
                .isEqualTo(CaptureRecord.Location.UNSETTLED);
    }

    @Test
    void aBatchWhoseNetDiffersFromItsItemsIsRejectedAndPostsNothing() {
        assertThatThrownBy(
                        () ->
                                inTransaction(
                                        () ->
                                                ledger.recordSettlementLine(
                                                        batch(List.of(a1000, a500, b2000), List.of(), 339_501))))
                .isInstanceOf(SettlementRejectedException.class);

        assertThat(SettlementTest.Balances.read(this, merchantA)).isEqualTo(beforeA);
        assertThat(SettlementTest.Balances.read(this, merchantB)).isEqualTo(beforeB);
    }

    @Test
    void manyConcurrentDuplicateBatchLinesLeaveExactlyOneSetOfEntriesAndCorrectBalances()
            throws Exception {
        BatchSettlementLine line = batch(List.of(a1000, a500, b2000), List.of(), 339_500);
        int callers = 16;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<Recorded>>> calls = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(callers)) {
            for (int i = 0; i < callers; i++) {
                calls.add(
                        pool.submit(
                                () -> {
                                    start.await();
                                    return inTransaction(() -> ledger.recordSettlementLine(line));
                                }));
            }
            start.countDown();
            List<Recorded> results = new ArrayList<>();
            for (Future<List<Recorded>> call : calls) {
                results.addAll(call.get());
            }

            assertThat(results).filteredOn(r -> r.outcome() == Recorded.Outcome.POSTED).hasSize(3);
            assertThat(results)
                    .filteredOn(r -> r.outcome() == Recorded.Outcome.ALREADY_POSTED)
                    .hasSize(3 * (callers - 1));
        }
        SettlementTest.Balances changeA = SettlementTest.Balances.read(this, merchantA).minus(beforeA);
        SettlementTest.Balances changeB = SettlementTest.Balances.read(this, merchantB).minus(beforeB);
        assertThat(changeA.fboCash()).isEqualTo(336_000);
        assertThat(changeA.pspClearing()).isEqualTo(-339_500);
        assertThat(changeA.unsettled()).isEqualTo(-144_000);
        assertThat(changeA.riskReserve()).isEqualTo(14_400);
        assertThat(changeA.maturing()).isEqualTo(129_600);
        assertThat(changeB.unsettled()).isEqualTo(-192_000);
        assertThat(changeB.maturing()).isEqualTo(192_000);
        assertThat(inTransaction(() -> ledger.maturityBuckets(merchantA)))
                .containsExactly(new MaturityBucket(NEW_MERCHANTS_MATURITY_DATE, 129_600));
        assertThat(inTransaction(() -> ledger.maturityBuckets(merchantB)))
                .containsExactly(new MaturityBucket(FRIDAY, 192_000));
    }

    private BatchSettlementLine batch(List<String> captures, List<Refund> refunds, long net) {
        return batch(captures, refunds, List.of(), net);
    }

    private BatchSettlementLine batch(
            List<String> captures, List<Refund> refunds, List<PayerAchReturn> achReturns, long net) {
        return new BatchSettlementLine(
                SettlementTest.newLineId(), "psp-a", captures, refunds, achReturns, net, THURSDAY);
    }

    private PayerAchReturn returned(String paymentId, long amount) {
        PayerAchReturn achReturn = new PayerAchReturn(paymentId, amount);
        inTransaction(() -> ledger.recordPayerAchReturn(achReturn));
        return achReturn;
    }

    private Refund refunded(String paymentId, long amount) {
        Refund refund = new Refund("refund-" + UUID.randomUUID(), paymentId, amount);
        inTransaction(() -> ledger.recordRefund(refund));
        return refund;
    }

    private static Entry entryFor(List<Recorded> recorded, String merchantId) {
        return recorded.stream()
                .map(Recorded::entry)
                .filter(e -> e.businessKey().endsWith(":" + merchantId))
                .findFirst()
                .orElseThrow();
    }

    private String captured(
            String merchantId, long amount, long platformFee, long pspFee, CaptureTerms terms) {
        String paymentId = newPaymentId();
        inTransaction(
                () ->
                        ledger.recordAchSucceeded(
                                new Capture(
                                        paymentId, merchantId, "psp-a", amount, platformFee, pspFee,
                                        WEDNESDAY, terms)));
        return paymentId;
    }
}
