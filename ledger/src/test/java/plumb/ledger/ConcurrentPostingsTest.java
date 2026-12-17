package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Phase 2 gate evidence (#80): postings over overlapping accounts, every one sent twice as a
 * duplicate retry, all at once. Captures, refunds, batch settlement lines that each span two
 * merchants, a maturation run and a reserve release all lock the same hot rows and the same
 * merchants' rows. They all finish without deadlock (Postgres would abort one of them), each event
 * posts exactly once, and the balances come out as if they had run one at a time.
 */
class ConcurrentPostingsTest extends LedgerTestBase {

    /** Far from every other test's dates, so no other test's runs reach this one's money. */
    static final LocalDate CAPTURED_ON = LocalDate.parse("2040-06-04"); // a Monday

    static final LocalDate SETTLED_ON = CAPTURED_ON.plusDays(1);

    /** Two business days after the capture: the maturity date of every capture here. */
    static final LocalDate MATURES_ON = LocalDate.parse("2040-06-06");

    static final CaptureTerms TERMS = new CaptureTerms(2, new BigDecimal("10"));

    /** What the PSP pays for each capture here: 1,000.00 less its 30.00 PSP fee. */
    static final long NET_OF_PSP_FEE = 97_000;

    static final int THREADS = 8;

    /** Long enough for every posting to finish, unless something is stuck. */
    static final Duration ALL_FINISHED = Duration.ofSeconds(60);

    @Autowired JdbcClient jdbc;

    final List<String> merchants = new ArrayList<>();
    final Map<String, Capture> captures = new HashMap<>();

    @Test
    void duplicatePostingsOverOverlappingAccountsAllFinishAndPostOnce() throws Exception {
        LedgerInvariants invariants = new LedgerInvariants(jdbc);
        LedgerInvariants.Snapshot before = invariants.snapshot();

        // Four merchants, each with a capture settled and maturing, and four unsettled captures.
        for (int m = 0; m < 4; m++) {
            merchants.add(openMerchant());
        }
        List<String> settled = new ArrayList<>();
        for (String merchantId : merchants) {
            settled.add(capture(merchantId, "psp-a"));
        }
        inTransaction(
                () ->
                        ledger.recordSettlementLine(
                                new BatchSettlementLine(
                                        "line-" + newPaymentId(), "psp-a", settled, List.of(),
                                        List.of(), 4 * NET_OF_PSP_FEE, CAPTURED_ON)));
        String[][] unsettled = new String[4][4];
        for (int m = 0; m < 4; m++) {
            for (int k = 0; k < 4; k++) {
                unsettled[m][k] = capture(merchants.get(m), k % 2 == 0 ? "psp-a" : "psp-b");
            }
        }

        List<Supplier<List<Recorded>>> postings = new ArrayList<>();
        List<Refund> refunds = new ArrayList<>();
        for (int m = 0; m < 4; m++) {
            String merchantId = merchants.get(m);
            // New captures, on both PSPs' clearing rows and the merchant's unsettled.
            for (String psp : List.of("psp-a", "psp-b")) {
                Capture capture = newCapture(merchantId, psp);
                postings.add(() -> List.of(ledger.recordAchSucceeded(capture)));
            }
            // A refund that takes from a maturity bucket the maturation run is emptying, and one
            // that takes from a capture's share of unsettled a settlement line is settling.
            for (Refund refund :
                    List.of(
                            new Refund("refund-" + newPaymentId(), settled.get(m), 30_000),
                            new Refund("refund-" + newPaymentId(), unsettled[m][0], 50_000))) {
                refunds.add(refund);
                postings.add(() -> List.of(ledger.recordRefund(refund)));
            }
        }
        // Eight lines, each settling two merchants' captures: every merchant is in four of them.
        for (int k = 0; k < 4; k++) {
            String psp = k % 2 == 0 ? "psp-a" : "psp-b";
            int[][] pairs = k < 2 ? new int[][] {{0, 1}, {2, 3}} : new int[][] {{1, 2}, {3, 0}};
            for (int[] pair : pairs) {
                BatchSettlementLine line =
                        new BatchSettlementLine(
                                "line-" + newPaymentId(),
                                psp,
                                List.of(unsettled[pair[0]][k], unsettled[pair[1]][k]),
                                List.of(),
                                List.of(),
                                2 * NET_OF_PSP_FEE,
                                SETTLED_ON);
                postings.add(() -> ledger.recordSettlementLine(line));
            }
        }
        postings.add(() -> ledger.runMaturation(MATURES_ON));
        postings.add(
                () -> ledger.releaseRiskReserve(CAPTURED_ON.plusDays(Ledger.RESERVE_HELD_FOR_DAYS)));

        List<Recorded> recorded = runAllAtOnceTwice(postings);

        Map<String, Integer> postedPerEntry = new HashMap<>();
        for (Recorded r : recorded) {
            postedPerEntry.merge(
                    r.entry().businessKey(),
                    r.outcome() == Recorded.Outcome.POSTED ? 1 : 0,
                    Integer::sum);
        }
        assertThat(postedPerEntry)
                .as("times each entry was posted")
                .allSatisfy((key, times) -> assertThat(times).as(key).isEqualTo(1));
        // Every merchant: seven captures of 960.00 net of the platform fee, less 800.00 refunded,
        // wherever the money now is.
        for (String merchantId : merchants) {
            assertThat(owed(merchantId)).as("what %s is owed", merchantId).isEqualTo(592_000);
        }
        invariants.assertAlwaysHold(before);

        // Settle the rest and net the refunds: the books then close.
        for (String psp : List.of("psp-a", "psp-b")) {
            List<String> rest =
                    captures.values().stream()
                            .filter(c -> c.psp().equals(psp))
                            .map(Capture::paymentId)
                            .filter(p -> location(p) == CaptureRecord.Location.UNSETTLED)
                            .toList();
            List<Refund> netted =
                    refunds.stream()
                            .filter(r -> captures.get(r.paymentId()).psp().equals(psp))
                            .toList();
            long net =
                    rest.size() * NET_OF_PSP_FEE - netted.stream().mapToLong(Refund::amount).sum();
            inTransaction(
                    () ->
                            ledger.recordSettlementLine(
                                    new BatchSettlementLine(
                                            "line-" + newPaymentId(), psp, rest, netted, List.of(),
                                            net, SETTLED_ON)));
        }
        LocalDate afterEverything = SETTLED_ON.plusDays(Ledger.RESERVE_HELD_FOR_DAYS + 15);
        inTransaction(() -> ledger.runMaturation(afterEverything));
        inTransaction(() -> ledger.releaseRiskReserve(afterEverything));
        invariants.assertAlwaysHold(before);
        invariants.assertSettled(before, merchants);
        for (String merchantId : merchants) {
            Account available = Account.merchant(merchantId, AccountType.AVAILABLE);
            assertThat(inTransaction(() -> ledger.balance(available)).posted())
                    .as("%s's available once everything matured and was released", merchantId)
                    .isEqualTo(592_000);
        }
    }

    /**
     * Sends every posting twice, shuffled, from {@value #THREADS} threads released together, each
     * in a transaction of its own, and returns what they all recorded.
     *
     * @throws AssertionError if any of them failed (a deadlock aborts one) or they don't all finish
     */
    private List<Recorded> runAllAtOnceTwice(List<Supplier<List<Recorded>>> postings)
            throws Exception {
        List<Supplier<List<Recorded>>> jobs = new ArrayList<>(postings);
        jobs.addAll(postings);
        Collections.shuffle(jobs, new Random(80));
        ExecutorService threads = Executors.newFixedThreadPool(THREADS);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<List<Recorded>>> results = new ArrayList<>();
            for (Supplier<List<Recorded>> job : jobs) {
                results.add(
                        threads.submit(
                                () -> {
                                    start.await();
                                    return inTransaction(job);
                                }));
            }
            start.countDown();
            threads.shutdown();
            assertThat(threads.awaitTermination(ALL_FINISHED.toSeconds(), TimeUnit.SECONDS))
                    .as("every posting finished")
                    .isTrue();
            List<Recorded> recorded = new ArrayList<>();
            for (Future<List<Recorded>> result : results) {
                recorded.addAll(result.get()); // rethrows what a posting threw
            }
            return recorded;
        } finally {
            threads.shutdownNow();
        }
    }

    private CaptureRecord.Location location(String paymentId) {
        return inTransaction(() -> ledger.capture(paymentId)).orElseThrow().location();
    }

    /** A merchant's payable less what it owes: what the platform holds for it in all. */
    private long owed(String merchantId) {
        long owed = 0;
        for (AccountType type : AccountType.values()) {
            if (type.owner() != AccountType.Owner.MERCHANT || type == AccountType.MERCHANT_LOSSES) {
                continue;
            }
            long posted =
                    inTransaction(() -> ledger.balance(Account.merchant(merchantId, type))).posted();
            owed += type.merchantPayable() ? posted : -posted;
        }
        return owed;
    }

    /** Records an ACH capture of 1,000.00, platform fee 40.00, PSP fee 30.00, and returns its payment id. */
    private String capture(String merchantId, String psp) {
        Capture capture = newCapture(merchantId, psp);
        inTransaction(() -> ledger.recordAchSucceeded(capture));
        return capture.paymentId();
    }

    private Capture newCapture(String merchantId, String psp) {
        Capture capture =
                new Capture(
                        newPaymentId(), merchantId, psp, 100_000, 4_000, 3_000, CAPTURED_ON, TERMS);
        captures.put(capture.paymentId(), capture);
        return capture;
    }
}
