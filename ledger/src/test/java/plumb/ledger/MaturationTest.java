package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The maturation run (ADR 0014): for a date the caller gives, each merchant's maturity buckets due
 * on that date or earlier move from maturing to available, in one entry per merchant.
 *
 * <p>Tests share one database, and a run looks at every merchant's buckets, so these captures
 * mature in 2001, years before any other test's, and each test looks only at its own merchant's
 * results.
 */
class MaturationTest extends LedgerTestBase {

    static final LocalDate WEDNESDAY = LocalDate.parse("2001-01-03");
    static final LocalDate THURSDAY = LocalDate.parse("2001-01-04");
    /** Wednesday plus 2 business days. */
    static final LocalDate FRIDAY = LocalDate.parse("2001-01-05");
    static final LocalDate NEXT_MONDAY = LocalDate.parse("2001-01-08");
    /** Wednesday plus 7 business days. */
    static final LocalDate FRIDAY_WEEK = LocalDate.parse("2001-01-12");

    static final CaptureTerms ESTABLISHED_MERCHANT = new CaptureTerms(2, BigDecimal.ZERO);
    static final CaptureTerms NEW_MERCHANT = new CaptureTerms(7, new BigDecimal("10"));

    String merchantId;

    @BeforeEach
    void aMerchant() {
        merchantId = openMerchant();
    }

    @Test
    void bucketsDueOnOrBeforeTheDateMoveToAvailableAndLaterOnesStayMaturing() {
        String maturesFriday = settledThursday(ESTABLISHED_MERCHANT);
        String maturesFridayWeek = settledThursday(NEW_MERCHANT);

        List<Recorded> results = inTransaction(() -> ledger.runMaturation(NEXT_MONDAY));

        assertThat(mine(results)).singleElement()
                .extracting(Recorded::outcome).isEqualTo(Recorded.Outcome.POSTED);
        Entry entry = mine(results).get(0).entry();
        assertThat(entry.kind()).isEqualTo(EntryKind.MATURATION);
        assertThat(entry.businessKey()).isEqualTo("maturation:2001-01-08:" + merchantId);
        assertThat(entry.lines())
                .containsExactly(
                        new Line(merchant(AccountType.MATURING), Side.DEBIT, 96_000),
                        new Line(merchant(AccountType.AVAILABLE), Side.CREDIT, 96_000));
        assertThat(posted(AccountType.AVAILABLE)).isEqualTo(96_000);
        assertThat(posted(AccountType.MATURING)).isEqualTo(86_400);
        assertThat(buckets()).containsExactly(new MaturityBucket(FRIDAY_WEEK, 86_400));
        assertThat(location(maturesFriday)).isEqualTo(CaptureRecord.Location.AVAILABLE);
        assertThat(location(maturesFridayWeek)).isEqualTo(CaptureRecord.Location.MATURING);
    }

    @Test
    void rerunningMaturationForTheSameDatePostsNothing() {
        settledThursday(ESTABLISHED_MERCHANT);
        settledThursday(NEW_MERCHANT);
        inTransaction(() -> ledger.runMaturation(NEXT_MONDAY));

        List<Recorded> rerun = inTransaction(() -> ledger.runMaturation(NEXT_MONDAY));

        assertThat(mine(rerun)).isEmpty();
        assertThat(posted(AccountType.AVAILABLE)).isEqualTo(96_000);
        assertThat(posted(AccountType.MATURING)).isEqualTo(86_400);
        assertThat(buckets()).containsExactly(new MaturityBucket(FRIDAY_WEEK, 86_400));
    }

    @Test
    void nothingMaturesBeforeItsMaturityDate() {
        settledThursday(ESTABLISHED_MERCHANT);

        List<Recorded> results = inTransaction(() -> ledger.runMaturation(THURSDAY));

        assertThat(mine(results)).isEmpty();
        assertThat(posted(AccountType.MATURING)).isEqualTo(96_000);
        assertThat(posted(AccountType.AVAILABLE)).isZero();
        assertThat(buckets()).containsExactly(new MaturityBucket(FRIDAY, 96_000));
    }

    @Test
    void aBucketMaturesOnItsMaturityDate() {
        String paymentId = settledThursday(ESTABLISHED_MERCHANT);

        inTransaction(() -> ledger.runMaturation(FRIDAY));

        assertThat(posted(AccountType.AVAILABLE)).isEqualTo(96_000);
        assertThat(posted(AccountType.MATURING)).isZero();
        assertThat(buckets()).isEmpty();
        assertThat(location(paymentId)).isEqualTo(CaptureRecord.Location.AVAILABLE);
    }

    @Test
    void everyDueBucketMaturesInOneEntry() {
        settledThursday(ESTABLISHED_MERCHANT);
        settledThursday(NEW_MERCHANT);

        List<Recorded> results = inTransaction(() -> ledger.runMaturation(FRIDAY_WEEK));

        assertThat(mine(results)).singleElement()
                .satisfies(
                        r ->
                                assertThat(r.entry().lines())
                                        .containsExactly(
                                                new Line(merchant(AccountType.MATURING), Side.DEBIT, 182_400),
                                                new Line(merchant(AccountType.AVAILABLE), Side.CREDIT, 182_400)));
        assertThat(posted(AccountType.MATURING)).isZero();
        assertThat(buckets()).isEmpty();
    }

    @Test
    void theBucketsSumToMaturingAfterSettlementAndAfterMaturation() {
        settledThursday(ESTABLISHED_MERCHANT);
        settledThursday(NEW_MERCHANT);
        settledThursday(NEW_MERCHANT);
        assertBucketsSumToMaturing();

        inTransaction(() -> ledger.runMaturation(NEXT_MONDAY));
        assertBucketsSumToMaturing();

        inTransaction(() -> ledger.runMaturation(FRIDAY_WEEK));
        assertBucketsSumToMaturing();
    }

    @Test
    void moneyReachingADueBucketAfterTheDatesRunWaitsForALaterRun() {
        settledThursday(ESTABLISHED_MERCHANT);
        inTransaction(() -> ledger.runMaturation(NEXT_MONDAY));
        // A settlement for Thursday processed late, after Monday's run.
        settledThursday(ESTABLISHED_MERCHANT);

        List<Recorded> rerun = inTransaction(() -> ledger.runMaturation(NEXT_MONDAY));

        assertThat(mine(rerun)).extracting(Recorded::outcome)
                .containsExactly(Recorded.Outcome.ALREADY_POSTED);
        assertThat(posted(AccountType.AVAILABLE)).isEqualTo(96_000);
        assertThat(buckets()).containsExactly(new MaturityBucket(FRIDAY, 96_000));

        inTransaction(() -> ledger.runMaturation(NEXT_MONDAY.plusDays(1)));

        assertThat(posted(AccountType.AVAILABLE)).isEqualTo(192_000);
        assertThat(buckets()).isEmpty();
    }

    private void assertBucketsSumToMaturing() {
        assertThat(buckets().stream().mapToLong(MaturityBucket::amount).sum())
                .isEqualTo(posted(AccountType.MATURING));
    }

    /** An ACH capture on Wednesday for $1,000 less a $40 platform fee and $30 PSP fee, settled Thursday. */
    private String settledThursday(CaptureTerms terms) {
        String paymentId = newPaymentId();
        inTransaction(
                () ->
                        ledger.recordAchSucceeded(
                                new Capture(
                                        paymentId, merchantId, "psp-a", 100_000, 4_000, 3_000,
                                        WEDNESDAY, terms)));
        inTransaction(
                () ->
                        ledger.recordSettlementLine(
                                new SettlementLine(
                                        SettlementTest.newLineId(), "psp-a", paymentId, 97_000,
                                        THURSDAY)));
        return paymentId;
    }

    /** The run's results for this test's merchant. */
    private List<Recorded> mine(List<Recorded> results) {
        return results.stream()
                .filter(
                        r ->
                                r.entry().lines().stream()
                                        .anyMatch(l -> l.account().owner().equals(merchantId)))
                .toList();
    }

    private long posted(AccountType type) {
        return inTransaction(() -> ledger.balance(merchant(type)).posted());
    }

    private List<MaturityBucket> buckets() {
        return inTransaction(() -> ledger.maturityBuckets(merchantId));
    }

    private CaptureRecord.Location location(String paymentId) {
        return inTransaction(() -> ledger.capture(paymentId)).orElseThrow().location();
    }

    private Account merchant(AccountType type) {
        return Account.merchant(merchantId, type);
    }
}
