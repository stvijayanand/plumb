package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import plumb.outbox.OutboxEvent;

/**
 * A capture and the expiry job on the same pending entry (ADR 0004): exactly one closing entry
 * commits, the loser is told the pending entry was already closed, and a capture the PSP confirms
 * after expiry still posts, as a late capture.
 *
 * <p>Authorizations here expire in 2002, after {@link ExpiryTest}'s and years before any other
 * test's; each test looks only at the expiry results for its own payment, and starts by expiring
 * every hold an earlier one left open.
 */
class LateCaptureTest extends LedgerTestBase {

    static final Instant PSP_EXPIRY = Instant.parse("2002-01-01T00:00:00Z");
    static final Instant AFTER_EXPIRY = PSP_EXPIRY.plus(Duration.ofHours(1));
    static final Duration UNBLOCKED = Duration.ofSeconds(10);
    static final Duration BLOCKED = Duration.ofMillis(500);

    String merchantId;
    String paymentId;
    Entry authorization;
    CaptureTest.Balances before;

    @BeforeEach
    void anAuthorizationPastItsExpiry() {
        ExpiryTest.expireEveryEarlierTestsHolds(this);
        merchantId = openMerchant();
        paymentId = newPaymentId();
        authorization =
                inTransaction(
                                () ->
                                        ledger.recordAuthorization(
                                                new Authorization(
                                                        paymentId, merchantId, "psp-a", 100_000, PSP_EXPIRY)))
                        .entry();
        before = CaptureTest.Balances.read(this, merchantId);
    }

    @Test
    void aCaptureRecordedAfterExpiryPostsAsALateCaptureWithNoPendingEntryClosed() {
        Recorded expiry = expire();

        Recorded late = inTransaction(() -> ledger.recordCapture(capture()));

        assertThat(late.outcome()).isEqualTo(Recorded.Outcome.POSTED_AS_LATE_CAPTURE);
        assertThat(late.entry().kind()).isEqualTo(EntryKind.CAPTURE);
        assertThat(late.entry().closedPendingEntry()).isEmpty();
        assertThat(closingEntry()).isEqualTo(expiry.entry());
        assertCapturedBalances();
        assertThat(inTransaction(() -> ledger.capture(paymentId))).isPresent();
    }

    @Test
    void aCaptureAfterAVoidAlsoPostsAsALateCapture() {
        inTransaction(() -> ledger.recordVoid(paymentId));

        Recorded late = inTransaction(() -> ledger.recordCapture(capture()));

        assertThat(late.outcome()).isEqualTo(Recorded.Outcome.POSTED_AS_LATE_CAPTURE);
        assertCapturedBalances();
    }

    @Test
    void replayingALateCaptureReturnsTheEntryAlreadyPosted() {
        expire();
        Entry late = inTransaction(() -> ledger.recordCapture(capture())).entry();

        Recorded replay = inTransaction(() -> ledger.recordCapture(capture()));

        assertThat(replay.outcome()).isEqualTo(Recorded.Outcome.ALREADY_POSTED);
        assertThat(replay.entry()).isEqualTo(late);
        assertCapturedBalances();
    }

    @Test
    void expiryAfterACaptureFindsNothingToExpire() {
        inTransaction(() -> ledger.recordCapture(capture()));

        assertThat(mine(inTransaction(() -> ledger.expirePendingEntries(AFTER_EXPIRY)))).isEmpty();
        assertCapturedBalances();
    }

    @Test
    void aCaptureThatLosesTheRaceToExpirySeesThePendingEntryAlreadyClosed() throws Exception {
        Recorded expiry;
        CompletableFuture<Recorded> capture;
        try (HeldTransaction<List<Recorded>> expiryRun =
                new HeldTransaction<>(() -> ledger.expirePendingEntries(AFTER_EXPIRY))) {
            expiry = mine(expiryRun.result()).getFirst();
            capture =
                    CompletableFuture.supplyAsync(
                            () -> inTransaction(() -> ledger.recordCapture(capture())));
            assertBlocked(capture);
        }

        Recorded lost = capture.get(UNBLOCKED.toMillis(), TimeUnit.MILLISECONDS);
        assertThat(lost.outcome()).isEqualTo(Recorded.Outcome.PENDING_ENTRY_ALREADY_CLOSED);
        assertThat(lost.entry()).as("the entry that closed it").isEqualTo(expiry.entry());
        assertThat(closingEntry()).isEqualTo(expiry.entry());
        assertThat(inTransaction(() -> ledger.capture(paymentId))).isEmpty();
        CaptureTest.Balances after = CaptureTest.Balances.read(this, merchantId);
        assertThat(after.unsettled().posted()).isZero();
        assertThat(after.unsettled().pending()).isZero();
        assertThat(after.pspClearing().posted()).isEqualTo(before.pspClearing().posted());
        assertThat(after.pspClearing().pending()).isEqualTo(before.pspClearing().pending() - 100_000);
        assertThat(events(merchantId))
                .as("the losing capture writes no event")
                .extracting(OutboxEvent::eventId)
                .containsExactly(authorization.id().value(), expiry.entry().id().value());

        // The PSP confirmed it, so the caller records it again: it posts as a late capture.
        Recorded late = inTransaction(() -> ledger.recordCapture(capture()));
        assertThat(late.outcome()).isEqualTo(Recorded.Outcome.POSTED_AS_LATE_CAPTURE);
        assertCapturedBalances();
        assertThat(events(merchantId).getLast().eventId()).isEqualTo(late.entry().id().value());
        assertThat(events(merchantId)).hasSize(3);
    }

    @Test
    void anExpiryThatLosesTheRaceToACaptureSeesThePendingEntryAlreadyClosed() throws Exception {
        Recorded captured;
        CompletableFuture<List<Recorded>> expiryRun;
        try (HeldTransaction<Recorded> capture =
                new HeldTransaction<>(() -> ledger.recordCapture(capture()))) {
            captured = capture.result();
            expiryRun =
                    CompletableFuture.supplyAsync(
                            () -> inTransaction(() -> ledger.expirePendingEntries(AFTER_EXPIRY)));
            assertBlocked(expiryRun);
        }

        assertThat(captured.outcome()).isEqualTo(Recorded.Outcome.POSTED);
        Recorded lost = mine(expiryRun.get(UNBLOCKED.toMillis(), TimeUnit.MILLISECONDS)).getFirst();
        assertThat(lost.outcome()).isEqualTo(Recorded.Outcome.PENDING_ENTRY_ALREADY_CLOSED);
        assertThat(lost.entry()).isEqualTo(captured.entry());
        assertThat(closingEntry()).isEqualTo(captured.entry());
        assertCapturedBalances();
    }

    private Recorded expire() {
        return mine(inTransaction(() -> ledger.expirePendingEntries(AFTER_EXPIRY))).getFirst();
    }

    /** The results for this test's payment. */
    private List<Recorded> mine(List<Recorded> results) {
        return ExpiryTest.mine(results, paymentId);
    }

    /** Replaying a void finds the entry that closed the pending entry: the read the tests use. */
    private Entry closingEntry() {
        Recorded voided = inTransaction(() -> ledger.recordVoid(paymentId));
        assertThat(voided.outcome()).isEqualTo(Recorded.Outcome.PENDING_ENTRY_ALREADY_CLOSED);
        return voided.entry();
    }

    /** The balances after one capture of 1,000 (fees 40 and 30), and no hold left open. */
    private void assertCapturedBalances() {
        CaptureTest.Balances after = CaptureTest.Balances.read(this, merchantId);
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

    private Capture capture() {
        return new Capture(
                paymentId,
                merchantId,
                "psp-a",
                100_000,
                4_000,
                3_000,
                LocalDate.parse("2001-12-31"),
                new CaptureTerms(7, new BigDecimal("10")));
    }

    private static void assertBlocked(CompletableFuture<?> call) throws InterruptedException {
        Thread.sleep(BLOCKED.toMillis());
        assertThat(call).isNotDone();
    }

    /**
     * Runs work in a transaction on another thread and holds the transaction open, uncommitted,
     * until closed; closing commits it.
     */
    private final class HeldTransaction<T> implements AutoCloseable {

        private final CountDownLatch done = new CountDownLatch(1);
        private final CountDownLatch commit = new CountDownLatch(1);
        private final CompletableFuture<T> transaction;
        private volatile T result;

        HeldTransaction(Supplier<T> work) throws InterruptedException {
            transaction =
                    CompletableFuture.supplyAsync(
                            () ->
                                    inTransaction(
                                            () -> {
                                                result = work.get();
                                                done.countDown();
                                                awaitCommit();
                                                return result;
                                            }));
            if (!done.await(UNBLOCKED.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("The held work never finished");
            }
        }

        T result() {
            return result;
        }

        private void awaitCommit() {
            try {
                commit.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void close() {
            commit.countDown();
            transaction.orTimeout(UNBLOCKED.toMillis(), TimeUnit.MILLISECONDS).join();
        }
    }
}
