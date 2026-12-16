package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Release of risk reserve as of a date (design doc section 4, ADRs 0006 and 0014): reserve held
 * back by a settlement goes back 30 calendar days later, Dr risk reserve / Cr available, repaying
 * due from merchant first.
 *
 * <p>The worked example: a $1,000 ACH payment captured Wednesday, platform fee $40, PSP fee $30, a
 * new merchant (delay after capture 7 business days, 10% reserve), settled Thursday: $96 held
 * back, released on Saturday 16 January, 30 days after.
 */
class ReserveReleaseTest extends LedgerTestBase {

    static final LocalDate WEDNESDAY = LocalDate.parse("2026-12-16");
    static final LocalDate THURSDAY = LocalDate.parse("2026-12-17");
    static final LocalDate FRIDAY = LocalDate.parse("2026-12-18");
    static final LocalDate DAY_29 = LocalDate.parse("2027-01-15");
    static final LocalDate DAY_30 = LocalDate.parse("2027-01-16");
    /** 30 days after Friday. */
    static final LocalDate DAY_31 = LocalDate.parse("2027-01-17");
    static final CaptureTerms NEW_MERCHANT = new CaptureTerms(7, new BigDecimal("10"));

    String merchantId;
    String paymentId;
    SettlementTest.Balances before;

    @BeforeEach
    void aSettledPayment() {
        merchantId = openMerchant();
        before = SettlementTest.Balances.read(this, merchantId);
        paymentId = captured(WEDNESDAY);
        settled(paymentId, THURSDAY);
        assertThat(posted(AccountType.RISK_RESERVE)).isEqualTo(9_600);
    }

    @Test
    void reserveHeldFewerThan30DaysStaysAndReserveAt30DaysMovesToAvailable() {
        assertThat(released(DAY_29)).isEmpty();
        assertThat(posted(AccountType.RISK_RESERVE)).isEqualTo(9_600);
        assertFboIdentity();

        List<Recorded> released = released(DAY_30);

        assertThat(released).hasSize(1);
        Recorded recorded = released.get(0);
        assertThat(recorded.outcome()).isEqualTo(Recorded.Outcome.POSTED);
        assertThat(recorded.entry().kind()).isEqualTo(EntryKind.RESERVE_RELEASE);
        assertThat(recorded.entry().businessKey())
                .isEqualTo("reserve-release:2027-01-16:" + merchantId);
        assertThat(recorded.entry().lines())
                .containsExactly(
                        new Line(merchant(AccountType.RISK_RESERVE), Side.DEBIT, 9_600),
                        new Line(merchant(AccountType.AVAILABLE), Side.CREDIT, 9_600));
        assertThat(posted(AccountType.RISK_RESERVE)).isZero();
        assertThat(posted(AccountType.AVAILABLE)).isEqualTo(9_600);
        assertFboIdentity();
    }

    @Test
    void rerunningAReleaseForTheSameDatePostsNothing() {
        released(DAY_30);
        SettlementTest.Balances afterFirst = SettlementTest.Balances.read(this, merchantId);

        assertThat(released(DAY_30)).isEmpty();

        assertThat(SettlementTest.Balances.read(this, merchantId)).isEqualTo(afterFirst);
        assertThat(holds()).isEmpty();
    }

    @Test
    void aReversalTakesReserveFromTheSoonestReleaseDateFirstAndTheReleaseLeavesItOut() {
        // A second payment, settled a day later: its $96 is released on day 31.
        String settledFriday = captured(THURSDAY);
        settled(settledFriday, FRIDAY);
        assertThat(holds())
                .containsExactly(new ReserveHold(DAY_30, 9_600), new ReserveHold(DAY_31, 9_600));
        // Empty maturing, so the next reversal reaches risk reserve.
        inTransaction(() -> ledger.recordRefund(new Refund(RefundTest.newRefundId(), paymentId, 86_400)));
        inTransaction(
                () -> ledger.recordRefund(new Refund(RefundTest.newRefundId(), settledFriday, 86_400)));

        inTransaction(() -> ledger.recordRefund(new Refund(RefundTest.newRefundId(), paymentId, 12_000)));

        assertThat(holds()).containsExactly(new ReserveHold(DAY_31, 7_200));
        assertThat(released(DAY_30)).isEmpty();
        assertThat(released(DAY_31))
                .singleElement()
                .satisfies(
                        r ->
                                assertThat(r.entry().lines())
                                        .containsExactly(
                                                new Line(
                                                        merchant(AccountType.RISK_RESERVE),
                                                        Side.DEBIT,
                                                        7_200),
                                                new Line(
                                                        merchant(AccountType.AVAILABLE),
                                                        Side.CREDIT,
                                                        7_200)));
        assertThat(posted(AccountType.RISK_RESERVE)).isZero();
    }

    List<ReserveHold> holds() {
        return inTransaction(() -> ledger.reserveHolds(merchantId));
    }

    /** This merchant's entries from a release run as of the date. */
    List<Recorded> released(LocalDate asOf) {
        return inTransaction(() -> ledger.releaseRiskReserve(asOf)).stream()
                .filter(r -> r.entry().businessKey().endsWith(":" + merchantId))
                .toList();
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

    String captured(LocalDate capturedOn) {
        String paymentId = newPaymentId();
        inTransaction(
                () ->
                        ledger.recordAchSucceeded(
                                new Capture(
                                        paymentId, merchantId, "psp-a", 100_000, 4_000, 3_000,
                                        capturedOn, NEW_MERCHANT)));
        return paymentId;
    }

    void settled(String paymentId, LocalDate settledOn) {
        inTransaction(
                () ->
                        ledger.recordSettlementLine(
                                new SettlementLine(
                                        SettlementTest.newLineId(), "psp-a", paymentId, 97_000,
                                        settledOn)));
    }

    long posted(AccountType type) {
        return inTransaction(() -> ledger.balance(merchant(type)).posted());
    }

    Account merchant(AccountType type) {
        return Account.merchant(merchantId, type);
    }
}
