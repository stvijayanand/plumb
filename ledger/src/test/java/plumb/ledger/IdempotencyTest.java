package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Entry ids derived from the business event make recording it idempotent (ADR 0004). */
class IdempotencyTest extends LedgerTestBase {

    static final Instant PSP_EXPIRY = Instant.parse("2026-12-20T09:00:00Z");

    String merchantId;
    String paymentId;
    Authorization authorization;

    @BeforeEach
    void aMerchantWithOpenAccounts() {
        merchantId = openMerchant();
        paymentId = newPaymentId();
        authorization = new Authorization(paymentId, merchantId, "psp-a", 100_000, PSP_EXPIRY);
    }

    @Test
    void replayingAnAuthorizationReturnsTheEntryAlreadyPosted() {
        Entry first = inTransaction(() -> ledger.recordAuthorization(authorization)).entry();

        Recorded replay = inTransaction(() -> ledger.recordAuthorization(authorization));

        assertThat(replay.outcome()).isEqualTo(Recorded.Outcome.ALREADY_POSTED);
        assertThat(replay.entry()).isEqualTo(first);
        assertThat(unsettledPending()).isEqualTo(100_000);
    }

    @Test
    void theSameEventInOneTransactionIsAlsoRecordedOnce() {
        Recorded replay =
                inTransaction(
                        () -> {
                            ledger.recordAuthorization(authorization);
                            return ledger.recordAuthorization(authorization);
                        });

        assertThat(replay.outcome()).isEqualTo(Recorded.Outcome.ALREADY_POSTED);
        assertThat(unsettledPending()).isEqualTo(100_000);
    }

    @Test
    void theSameEntryIdWithADifferentPayloadIsAConflict() {
        inTransaction(() -> ledger.recordAuthorization(authorization));
        Authorization differentAmount =
                new Authorization(paymentId, merchantId, "psp-a", 99_999, PSP_EXPIRY);

        assertThatThrownBy(() -> inTransaction(() -> ledger.recordAuthorization(differentAmount)))
                .isInstanceOf(EntryConflictException.class);
        assertThat(unsettledPending()).isEqualTo(100_000);
    }

    @Test
    void manyConcurrentDuplicateAuthorizationsLeaveExactlyOneEntry() throws Exception {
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
                                            () -> ledger.recordAuthorization(authorization));
                                }));
            }
            start.countDown();
            List<Recorded> results = new ArrayList<>();
            for (Future<Recorded> call : calls) {
                results.add(call.get());
            }

            assertThat(results)
                    .filteredOn(r -> r.outcome() == Recorded.Outcome.POSTED)
                    .hasSize(1);
            assertThat(results)
                    .filteredOn(r -> r.outcome() == Recorded.Outcome.ALREADY_POSTED)
                    .hasSize(callers - 1);
            assertThat(results).extracting(r -> r.entry().id()).containsOnly(results.get(0).entry().id());
        }
        assertThat(unsettledPending()).isEqualTo(100_000);
    }

    private long unsettledPending() {
        return inTransaction(() -> ledger.balance(Account.unsettled(merchantId))).pending();
    }
}
