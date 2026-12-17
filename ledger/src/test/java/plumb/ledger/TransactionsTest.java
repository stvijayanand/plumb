package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import org.springframework.transaction.IllegalTransactionStateException;

/** The ledger joins the caller's transaction, never commits it, and locks only what it must. */
class TransactionsTest extends LedgerTestBase {

    /** Long enough for a statement that isn't blocked to finish. */
    static final Duration UNBLOCKED = Duration.ofSeconds(10);

    /** Long enough for a statement that would finish to have finished, were it not blocked. */
    static final Duration BLOCKED = Duration.ofMillis(500);

    String merchantId;
    String paymentId;
    Authorization authorization;

    @BeforeEach
    void aMerchantWithOpenAccounts() {
        merchantId = openMerchant();
        paymentId = newPaymentId();
        authorization =
                new Authorization(
                        paymentId, merchantId, "psp-a", 100_000, Instant.parse("2026-12-20T09:00:00Z"));
    }

    @Test
    void everyOperationRequiresTheCallersTransaction() {
        assertThatThrownBy(() -> ledger.recordAuthorization(authorization))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> ledger.recordVoid(paymentId))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> ledger.recordCapture(capture()))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> ledger.recordAchSucceeded(capture()))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> ledger.expirePendingEntries(Instant.parse("2000-01-01T00:00:00Z")))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(
                        () ->
                                ledger.recordSettlementLine(
                                        new SettlementLine(
                                                "line-1", "psp-a", paymentId, 97_000,
                                                LocalDate.parse("2026-12-17"))))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(
                        () ->
                                ledger.recordSettlementLine(
                                        new BatchSettlementLine(
                                                "line-2", "psp-a", List.of(paymentId), List.of(), List.of(),
                                                97_000, LocalDate.parse("2026-12-17"))))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> ledger.capture(paymentId))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> ledger.maturityBuckets(merchantId))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> ledger.openMerchantAccounts(newMerchantId()))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> ledger.balanceForUpdate(Account.unsettled(merchantId)))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void whenTheCallersTransactionRollsBackTheEntryIsGone() {
        EntryId id =
                transactions.execute(
                        status -> {
                            Recorded recorded = ledger.recordAuthorization(authorization);
                            status.setRollbackOnly();
                            return recorded.entry().id();
                        });

        assertThat(inTransaction(() -> ledger.entry(id))).isEmpty();
        assertThat(inTransaction(() -> ledger.balance(Account.unsettled(merchantId))).pending())
                .isZero();
    }

    @Test
    void theLedgerNeverCommitsTheCallersTransaction() {
        EntryId id =
                transactions.execute(
                        status -> {
                            EntryId recorded = ledger.recordAuthorization(authorization).entry().id();
                            ledger.recordVoid(paymentId);
                            ledger.balanceForUpdate(Account.unsettled(merchantId));
                            // Still uncommitted: another transaction can't see the entry yet.
                            assertThat(inOtherTransaction(() -> ledger.entry(recorded)))
                                    .isEmpty();
                            status.setRollbackOnly();
                            return recorded;
                        });

        assertThat(inTransaction(() -> ledger.entry(id))).isEmpty();
    }

    @Test
    void aBalanceReadForUpdateHoldsItsRowLockUntilTheCallersTransactionEnds() throws Exception {
        Account unsettled = Account.unsettled(merchantId);
        try (RowLockHolder holder = new RowLockHolder(unsettled)) {
            CompletableFuture<Balance> other =
                    supplyOnOwnThread(
                            () -> inTransaction(() -> ledger.balanceForUpdate(unsettled)));

            assertBlocked(other);

            holder.release();
            assertThat(other.get(UNBLOCKED.toMillis(), TimeUnit.MILLISECONDS).posted()).isZero();
        }
    }

    @Test
    void authorizationAndVoidTakeNoLockOnThePspClearingBalanceRow() throws Exception {
        RowLockHolder holder = new RowLockHolder(Account.pspClearing("psp-a"));
        try {
            CompletableFuture<Recorded> authorizeThenVoid =
                    supplyOnOwnThread(
                            () -> {
                                inTransaction(() -> ledger.recordAuthorization(authorization));
                                return inTransaction(() -> ledger.recordVoid(paymentId));
                            });

            assertThat(authorizeThenVoid.get(UNBLOCKED.toMillis(), TimeUnit.MILLISECONDS).outcome())
                    .isEqualTo(Recorded.Outcome.POSTED);
        } finally {
            holder.close();
        }
    }

    @Test
    void aCaptureWaitsForTheHotBalanceRowsItPostsTo() throws Exception {
        inTransaction(() -> ledger.recordAuthorization(authorization));
        try (RowLockHolder holder = new RowLockHolder(Account.platformFeeRevenue())) {
            CompletableFuture<Recorded> capture =
                    supplyOnOwnThread(
                            () -> inTransaction(() -> ledger.recordCapture(capture())));

            assertBlocked(capture);

            holder.release();
            assertThat(capture.get(UNBLOCKED.toMillis(), TimeUnit.MILLISECONDS).outcome())
                    .isEqualTo(Recorded.Outcome.POSTED);
        }
    }

    @Test
    void aReplayedRefundOrPayerAchReturnTakesNoLockOnAnyBalanceRow() throws Exception {
        // Two ACH payments: one refunded in full, one returned in full, each once only.
        inTransaction(() -> ledger.recordAchSucceeded(capture()));
        String returnedPayment = newPaymentId();
        inTransaction(
                () ->
                        ledger.recordAchSucceeded(
                                new Capture(
                                        returnedPayment,
                                        merchantId,
                                        "psp-a",
                                        100_000,
                                        4_000,
                                        3_000,
                                        LocalDate.parse("2026-12-16"),
                                        new CaptureTerms(2, BigDecimal.ZERO))));
        Refund refund = new Refund("refund-" + paymentId, paymentId, 100_000);
        PayerAchReturn achReturn = new PayerAchReturn(returnedPayment, 100_000);
        Recorded refunded = inTransaction(() -> ledger.recordRefund(refund));
        Recorded returned = inTransaction(() -> ledger.recordPayerAchReturn(achReturn));
        // The hot rows a reversal locks, and one of the merchant's.
        List<RowLockHolder> holders =
                List.of(
                        new RowLockHolder(Account.fboCash()),
                        new RowLockHolder(Account.operatingCash()),
                        new RowLockHolder(Account.unsettled(merchantId)));
        try {
            CompletableFuture<List<Recorded>> replays =
                    supplyOnOwnThread(
                            () ->
                                    List.of(
                                            inTransaction(() -> ledger.recordRefund(refund)),
                                            inTransaction(() -> ledger.recordPayerAchReturn(achReturn))));

            assertThat(replays.get(UNBLOCKED.toMillis(), TimeUnit.MILLISECONDS))
                    .containsExactly(
                            new Recorded(Recorded.Outcome.ALREADY_POSTED, refunded.entry()),
                            new Recorded(Recorded.Outcome.ALREADY_POSTED, returned.entry()));
        } finally {
            holders.forEach(RowLockHolder::close);
        }
    }

    @Test
    void whenTheCallersTransactionRollsBackTheCaptureAndItsRecordAreGone() {
        inTransaction(() -> ledger.recordAuthorization(authorization));

        transactions.executeWithoutResult(
                status -> {
                    ledger.recordCapture(capture());
                    status.setRollbackOnly();
                });

        assertThat(inTransaction(() -> ledger.capture(paymentId))).isEmpty();
        Balance unsettled = inTransaction(() -> ledger.balance(Account.unsettled(merchantId)));
        assertThat(unsettled.posted()).isZero();
        assertThat(unsettled.pending()).isEqualTo(100_000);
    }

    private Capture capture() {
        return new Capture(
                paymentId,
                merchantId,
                "psp-a",
                100_000,
                4_000,
                3_000,
                LocalDate.parse("2026-12-16"),
                new CaptureTerms(2, BigDecimal.ZERO));
    }

    private <T> T inOtherTransaction(Supplier<T> work) {
        return supplyOnOwnThread(() -> inTransaction(work)).join();
    }

    /**
     * Runs the work on a new thread, not the common pool: a call that blocks on a row lock holds
     * its thread, and on a machine with few cores the common pool has too few threads for the
     * lock holders and the call under test together.
     */
    private static <T> CompletableFuture<T> supplyOnOwnThread(Supplier<T> work) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Thread thread =
                new Thread(
                        () -> {
                            try {
                                result.complete(work.get());
                            } catch (Throwable e) {
                                result.completeExceptionally(e);
                            }
                        });
        thread.setDaemon(true);
        thread.start();
        return result;
    }

    private static CompletableFuture<Void> runOnOwnThread(Runnable work) {
        return supplyOnOwnThread(
                () -> {
                    work.run();
                    return null;
                });
    }

    private static void assertBlocked(CompletableFuture<?> call) throws InterruptedException {
        Thread.sleep(BLOCKED.toMillis());
        assertThat(call).isNotDone();
    }

    /**
     * Holds a row lock on an account's balance row, taken with {@link Ledger#balanceForUpdate}, in
     * a transaction on another thread until released.
     */
    private final class RowLockHolder implements AutoCloseable {

        private final CountDownLatch locked = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final CompletableFuture<Void> transaction;

        RowLockHolder(Account account) throws InterruptedException {
            transaction =
                    runOnOwnThread(
                            () ->
                                    inTransaction(
                                            () -> {
                                                ledger.balanceForUpdate(account);
                                                locked.countDown();
                                                awaitRelease();
                                            }));
            if (!locked.await(UNBLOCKED.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("Never took the lock on " + account);
            }
        }

        private void awaitRelease() {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        void release() {
            release.countDown();
        }

        @Override
        public void close() {
            release();
            transaction.orTimeout(UNBLOCKED.toMillis(), TimeUnit.MILLISECONDS).join();
        }
    }
}
