package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * A retried or replayed capture maps to the same entry (ADR 0004), and concurrent captures queue
 * on the hot balance rows instead of deadlocking.
 */
class CaptureIdempotencyTest extends LedgerTestBase {

    static final CaptureTerms TERMS = new CaptureTerms(2, BigDecimal.ZERO);
    static final LocalDate WEDNESDAY = LocalDate.parse("2026-12-16");

    @Test
    void replayingACaptureReturnsTheEntryAlreadyPosted() {
        String merchantId = openMerchant();
        String paymentId = authorized(merchantId);
        Entry first = inTransaction(() -> ledger.recordCapture(capture(paymentId, merchantId, 4_000)))
                .entry();

        Recorded replay =
                inTransaction(() -> ledger.recordCapture(capture(paymentId, merchantId, 4_000)));

        assertThat(replay.outcome()).isEqualTo(Recorded.Outcome.ALREADY_POSTED);
        assertThat(replay.entry()).isEqualTo(first);
        assertThat(unsettled(merchantId).posted()).isEqualTo(96_000);
    }

    @Test
    void aCaptureReplayedWithADifferentFeeIsAConflict() {
        String merchantId = openMerchant();
        String paymentId = authorized(merchantId);
        inTransaction(() -> ledger.recordCapture(capture(paymentId, merchantId, 4_000)));

        assertThatThrownBy(
                        () ->
                                inTransaction(
                                        () ->
                                                ledger.recordCapture(
                                                        capture(paymentId, merchantId, 3_999))))
                .isInstanceOf(EntryConflictException.class);
        assertThat(unsettled(merchantId).posted()).isEqualTo(96_000);
    }

    @Test
    void manyConcurrentDuplicateCapturesLeaveExactlyOneEntryAndCorrectBalances() throws Exception {
        String merchantId = openMerchant();
        String paymentId = authorized(merchantId);
        Balance pspClearing = inTransaction(() -> ledger.balance(Account.pspClearing("psp-a")));
        Balance feeRevenue = inTransaction(() -> ledger.balance(Account.platformFeeRevenue()));

        List<Recorded> results =
                concurrently(
                        16,
                        i -> () -> ledger.recordCapture(capture(paymentId, merchantId, 4_000)));

        assertThat(results).filteredOn(r -> r.outcome() == Recorded.Outcome.POSTED).hasSize(1);
        assertThat(results).extracting(r -> r.entry().id()).containsOnly(results.get(0).entry().id());
        assertThat(unsettled(merchantId).posted()).isEqualTo(96_000);
        assertThat(unsettled(merchantId).pending()).isZero();
        Balance pspClearingAfter =
                inTransaction(() -> ledger.balance(Account.pspClearing("psp-a")));
        assertThat(pspClearingAfter.posted() - pspClearing.posted()).isEqualTo(97_000);
        assertThat(pspClearingAfter.pending() - pspClearing.pending()).isEqualTo(-100_000);
        assertThat(
                        inTransaction(() -> ledger.balance(Account.platformFeeRevenue())).posted()
                                - feeRevenue.posted())
                .isEqualTo(4_000);
        assertThat(inTransaction(() -> ledger.capture(paymentId))).isPresent();
    }

    @Test
    void concurrentCapturesForDifferentMerchantsAllPostOnTheSameHotRows() throws Exception {
        int callers = 16;
        List<String> merchants = new ArrayList<>();
        List<String> payments = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            String merchantId = openMerchant();
            merchants.add(merchantId);
            payments.add(authorized(merchantId));
        }
        Balance pspClearing = inTransaction(() -> ledger.balance(Account.pspClearing("psp-a")));
        Balance feeRevenue = inTransaction(() -> ledger.balance(Account.platformFeeRevenue()));

        List<Recorded> results =
                concurrently(
                        callers,
                        i ->
                                () ->
                                        i % 2 == 0
                                                ? ledger.recordCapture(
                                                        capture(payments.get(i), merchants.get(i), 4_000))
                                                : ledger.recordAchSucceeded(
                                                        capture(newPaymentId(), merchants.get(i), 4_000)));

        assertThat(results).allMatch(r -> r.outcome() == Recorded.Outcome.POSTED);
        assertThat(
                        inTransaction(() -> ledger.balance(Account.pspClearing("psp-a"))).posted()
                                - pspClearing.posted())
                .isEqualTo(callers * 97_000L);
        assertThat(
                        inTransaction(() -> ledger.balance(Account.platformFeeRevenue())).posted()
                                - feeRevenue.posted())
                .isEqualTo(callers * 4_000L);
    }

    interface Call {
        Callable<Recorded> forCaller(int i);
    }

    /** Runs each caller's call in its own transaction, all released at once. */
    private List<Recorded> concurrently(int callers, Call call) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Recorded>> calls = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(callers)) {
            for (int i = 0; i < callers; i++) {
                Callable<Recorded> work = call.forCaller(i);
                calls.add(
                        pool.submit(
                                () -> {
                                    start.await();
                                    return inTransaction(
                                            () -> {
                                                try {
                                                    return work.call();
                                                } catch (Exception e) {
                                                    throw new IllegalStateException(e);
                                                }
                                            });
                                }));
            }
            start.countDown();
            List<Recorded> results = new ArrayList<>();
            for (Future<Recorded> future : calls) {
                results.add(future.get());
            }
            return results;
        }
    }

    private String authorized(String merchantId) {
        String paymentId = newPaymentId();
        inTransaction(
                () ->
                        ledger.recordAuthorization(
                                new Authorization(
                                        paymentId,
                                        merchantId,
                                        "psp-a",
                                        100_000,
                                        Instant.parse("2026-12-20T09:00:00Z"))));
        return paymentId;
    }

    private Balance unsettled(String merchantId) {
        return inTransaction(() -> ledger.balance(Account.unsettled(merchantId)));
    }

    static Capture capture(String paymentId, String merchantId, long platformFee) {
        return new Capture(
                paymentId, merchantId, "psp-a", 100_000, platformFee, 3_000, WEDNESDAY, TERMS);
    }
}
