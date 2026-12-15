package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A PSP settlement line for a single capture (design doc section 4, ADR 0014): one entry for the
 * line and the margin sweep, and one for the merchant, which moves its net out of unsettled into
 * risk reserve and maturing, or straight to available once the maturity date has arrived.
 *
 * <p>The worked example: $1,000 card payment, platform fee $40, PSP fee $30, a new merchant
 * (delay after capture 7 business days, 10% reserve).
 */
class SettlementTest extends LedgerTestBase {

    static final LocalDate WEDNESDAY = LocalDate.parse("2026-12-16");
    static final LocalDate THURSDAY = LocalDate.parse("2026-12-17");
    static final LocalDate FRIDAY = LocalDate.parse("2026-12-18");
    /** Wednesday plus 7 business days. */
    static final LocalDate NEW_MERCHANTS_MATURITY_DATE = LocalDate.parse("2026-12-25");
    static final CaptureTerms NEW_MERCHANT = new CaptureTerms(7, new BigDecimal("10"));
    static final CaptureTerms ESTABLISHED_MERCHANT = new CaptureTerms(2, BigDecimal.ZERO);

    String merchantId;
    String paymentId;
    Balances beforeCapture;

    @BeforeEach
    void aMerchant() {
        merchantId = openMerchant();
        paymentId = newPaymentId();
        beforeCapture = Balances.read(this, merchantId);
    }

    @Test
    void theWorkedSettlementGivesTheDesignDocsBalances() {
        cardCaptured(NEW_MERCHANT);

        List<Recorded> recorded = inTransaction(() -> ledger.recordSettlementLine(line(97_000, THURSDAY)));

        assertThat(recorded).extracting(Recorded::outcome).containsOnly(Recorded.Outcome.POSTED);
        Balances change = Balances.read(this, merchantId).minus(beforeCapture);
        assertThat(change.fboCash()).isEqualTo(96_000);
        assertThat(change.operatingCash()).isEqualTo(1_000);
        assertThat(change.pspClearing()).isZero();
        assertThat(change.unsettled()).isZero();
        assertThat(change.riskReserve()).isEqualTo(9_600);
        assertThat(change.maturing()).isEqualTo(86_400);
        assertThat(change.available()).isZero();
        assertThat(inTransaction(() -> ledger.maturityBuckets(merchantId)))
                .containsExactly(new MaturityBucket(NEW_MERCHANTS_MATURITY_DATE, 86_400));
        assertThat(inTransaction(() -> ledger.capture(paymentId)).orElseThrow().location())
                .isEqualTo(CaptureRecord.Location.MATURING);
    }

    @Test
    void theLineEntryAndTheMerchantEntryHaveTheDesignDocsLines() {
        cardCaptured(NEW_MERCHANT);
        String lineId = newLineId();

        List<Recorded> recorded =
                inTransaction(() -> ledger.recordSettlementLine(line(lineId, 97_000, THURSDAY)));

        assertThat(recorded).hasSize(2);
        Entry lineEntry = recorded.get(0).entry();
        assertThat(lineEntry.kind()).isEqualTo(EntryKind.SETTLEMENT);
        assertThat(lineEntry.businessKey()).isEqualTo("settlement:" + lineId);
        assertThat(lineEntry.lines())
                .containsExactly(
                        new Line(Account.fboCash(), Side.DEBIT, 97_000),
                        new Line(Account.pspClearing("psp-a"), Side.CREDIT, 97_000),
                        new Line(Account.operatingCash(), Side.DEBIT, 1_000),
                        new Line(Account.fboCash(), Side.CREDIT, 1_000));
        Entry merchantEntry = recorded.get(1).entry();
        assertThat(merchantEntry.kind()).isEqualTo(EntryKind.SETTLEMENT);
        assertThat(merchantEntry.businessKey()).isEqualTo("settlement:" + lineId + ":" + merchantId);
        assertThat(merchantEntry.lines())
                .containsExactly(
                        new Line(Account.unsettled(merchantId), Side.DEBIT, 96_000),
                        new Line(merchant(AccountType.RISK_RESERVE), Side.CREDIT, 9_600),
                        new Line(merchant(AccountType.MATURING), Side.CREDIT, 86_400));
    }

    @Test
    void anAchCaptureThatHasWaitedOutItsMaturityDateSettlesStraightToAvailable() {
        // Wednesday plus 2 business days: Friday, the day it settles.
        inTransaction(() -> ledger.recordAchSucceeded(capture(ESTABLISHED_MERCHANT)));

        inTransaction(() -> ledger.recordSettlementLine(line(97_000, FRIDAY)));

        Balances change = Balances.read(this, merchantId).minus(beforeCapture);
        assertThat(change.available()).isEqualTo(96_000);
        assertThat(change.maturing()).isZero();
        assertThat(change.riskReserve()).isZero();
        assertThat(change.unsettled()).isZero();
        assertThat(change.pspClearing()).isZero();
        assertThat(inTransaction(() -> ledger.maturityBuckets(merchantId))).isEmpty();
        assertThat(inTransaction(() -> ledger.capture(paymentId)).orElseThrow().location())
                .isEqualTo(CaptureRecord.Location.AVAILABLE);
    }

    @Test
    void aCaptureSettledBeforeItsMaturityDateGoesToMaturing() {
        // Wednesday plus 2 business days is Friday; Thursday's settlement is a day early.
        inTransaction(() -> ledger.recordAchSucceeded(capture(ESTABLISHED_MERCHANT)));

        inTransaction(() -> ledger.recordSettlementLine(line(97_000, THURSDAY)));

        Balances change = Balances.read(this, merchantId).minus(beforeCapture);
        assertThat(change.maturing()).isEqualTo(96_000);
        assertThat(change.available()).isZero();
        assertThat(inTransaction(() -> ledger.maturityBuckets(merchantId)))
                .containsExactly(new MaturityBucket(FRIDAY, 96_000));
    }

    @Test
    void pspClearingAndUnsettledAreBackToZeroAndFboCashEqualsTheMerchantMoneyItHolds() {
        cardCaptured(NEW_MERCHANT);

        inTransaction(() -> ledger.recordSettlementLine(line(97_000, THURSDAY)));

        Balances change = Balances.read(this, merchantId).minus(beforeCapture);
        assertThat(change.pspClearing()).isZero();
        assertThat(change.unsettled()).isZero();
        assertThat(change.fboCash())
                .isEqualTo(
                        change.available()
                                + change.maturing()
                                + change.riskReserve()
                                + change.payoutsInTransit());
    }

    @Test
    void replayingASettlementLinePostsNothingNew() {
        cardCaptured(NEW_MERCHANT);
        SettlementLine line = line(97_000, THURSDAY);
        List<Recorded> first = inTransaction(() -> ledger.recordSettlementLine(line));
        Balances settled = Balances.read(this, merchantId);

        List<Recorded> replay = inTransaction(() -> ledger.recordSettlementLine(line));

        assertThat(replay).extracting(Recorded::outcome)
                .containsOnly(Recorded.Outcome.ALREADY_POSTED);
        assertThat(replay).extracting(Recorded::entry)
                .isEqualTo(first.stream().map(Recorded::entry).toList());
        assertThat(Balances.read(this, merchantId)).isEqualTo(settled);
        assertThat(inTransaction(() -> ledger.maturityBuckets(merchantId)))
                .containsExactly(new MaturityBucket(NEW_MERCHANTS_MATURITY_DATE, 86_400));
    }

    @Test
    void theHoldbackIsRoundedToTheNearestCentHalfUp() {
        // Net 96,005 at 10% is 9,600.5 cents: 9,601 held back, 86,404 maturing.
        inTransaction(
                () ->
                        ledger.recordAchSucceeded(
                                new Capture(
                                        paymentId, merchantId, "psp-a", 100_005, 4_000, 3_000,
                                        WEDNESDAY, NEW_MERCHANT)));

        inTransaction(() -> ledger.recordSettlementLine(line(97_005, THURSDAY)));

        Balances change = Balances.read(this, merchantId).minus(beforeCapture);
        assertThat(change.riskReserve()).isEqualTo(9_601);
        assertThat(change.maturing()).isEqualTo(86_404);
    }

    @Test
    void aPspFeeAboveThePlatformFeeFlipsTheMarginSweep() {
        inTransaction(
                () ->
                        ledger.recordAchSucceeded(
                                new Capture(
                                        paymentId, merchantId, "psp-a", 100_000, 2_000, 3_000,
                                        WEDNESDAY, ESTABLISHED_MERCHANT)));

        inTransaction(() -> ledger.recordSettlementLine(line(97_000, THURSDAY)));

        Balances change = Balances.read(this, merchantId).minus(beforeCapture);
        assertThat(change.operatingCash()).isEqualTo(-1_000);
        assertThat(change.fboCash()).isEqualTo(98_000);
        assertThat(change.maturing()).isEqualTo(98_000);
    }

    @Test
    void aLineWhoseNetDiffersFromTheCapturesIsRejectedAndPostsNothing() {
        cardCaptured(NEW_MERCHANT);

        assertRejectedAndPostsNothing(line(97_001, THURSDAY));
    }

    @Test
    void aLineFromAnotherPspIsRejectedAndPostsNothing() {
        cardCaptured(NEW_MERCHANT);

        assertRejectedAndPostsNothing(
                new SettlementLine(newLineId(), "psp-b", paymentId, 97_000, THURSDAY));
    }

    @Test
    void aLineForAPaymentNeverCapturedIsRejected() {
        assertThatThrownBy(
                        () -> inTransaction(() -> ledger.recordSettlementLine(line(97_000, THURSDAY))))
                .isInstanceOf(SettlementRejectedException.class);
    }

    @Test
    void aSecondLineForACaptureAlreadySettledIsRejectedAndPostsNothing() {
        cardCaptured(NEW_MERCHANT);
        inTransaction(() -> ledger.recordSettlementLine(line(97_000, THURSDAY)));
        Balances settled = Balances.read(this, merchantId);

        assertThatThrownBy(
                        () -> inTransaction(() -> ledger.recordSettlementLine(line(97_000, FRIDAY))))
                .isInstanceOf(SettlementRejectedException.class);

        assertThat(Balances.read(this, merchantId)).isEqualTo(settled);
    }

    private void assertRejectedAndPostsNothing(SettlementLine rejected) {
        Balances before = Balances.read(this, merchantId);

        assertThatThrownBy(() -> inTransaction(() -> ledger.recordSettlementLine(rejected)))
                .isInstanceOf(SettlementRejectedException.class);

        assertThat(Balances.read(this, merchantId)).isEqualTo(before);
        assertThat(inTransaction(() -> ledger.capture(paymentId)).orElseThrow().location())
                .isEqualTo(CaptureRecord.Location.UNSETTLED);
    }

    private void cardCaptured(CaptureTerms terms) {
        inTransaction(
                () -> {
                    ledger.recordAuthorization(
                            new Authorization(
                                    paymentId,
                                    merchantId,
                                    "psp-a",
                                    100_000,
                                    Instant.parse("2026-12-20T09:00:00Z")));
                    return ledger.recordCapture(capture(terms));
                });
    }

    private Capture capture(CaptureTerms terms) {
        return new Capture(paymentId, merchantId, "psp-a", 100_000, 4_000, 3_000, WEDNESDAY, terms);
    }

    private SettlementLine line(long net, LocalDate settledOn) {
        return line(newLineId(), net, settledOn);
    }

    private SettlementLine line(String lineId, long net, LocalDate settledOn) {
        return new SettlementLine(lineId, "psp-a", paymentId, net, settledOn);
    }

    private Account merchant(AccountType type) {
        return Account.merchant(merchantId, type);
    }

    static String newLineId() {
        return "line-" + UUID.randomUUID();
    }

    /** The posted balances a settlement touches, read in one go. */
    record Balances(
            long fboCash,
            long operatingCash,
            long pspClearing,
            long unsettled,
            long maturing,
            long available,
            long riskReserve,
            long payoutsInTransit) {

        static Balances read(LedgerTestBase test, String merchantId) {
            return test.inTransaction(
                    () ->
                            new Balances(
                                    posted(test, Account.fboCash()),
                                    posted(test, Account.operatingCash()),
                                    posted(test, Account.pspClearing("psp-a")),
                                    posted(test, Account.unsettled(merchantId)),
                                    posted(test, Account.merchant(merchantId, AccountType.MATURING)),
                                    posted(test, Account.merchant(merchantId, AccountType.AVAILABLE)),
                                    posted(test, Account.merchant(merchantId, AccountType.RISK_RESERVE)),
                                    posted(
                                            test,
                                            Account.merchant(
                                                    merchantId, AccountType.PAYOUTS_IN_TRANSIT))));
        }

        private static long posted(LedgerTestBase test, Account account) {
            return test.ledger.balance(account).posted();
        }

        Balances minus(Balances other) {
            return new Balances(
                    fboCash - other.fboCash,
                    operatingCash - other.operatingCash,
                    pspClearing - other.pspClearing,
                    unsettled - other.unsettled,
                    maturing - other.maturing,
                    available - other.available,
                    riskReserve - other.riskReserve,
                    payoutsInTransit - other.payoutsInTransit);
        }
    }
}
