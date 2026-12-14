package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A void closes the authorization's pending entry and posts nothing (design doc section 4). */
class VoidTest extends LedgerTestBase {

    String merchantId;
    String paymentId;
    Entry authorization;

    @BeforeEach
    void anAuthorizedPayment() {
        merchantId = openMerchant();
        paymentId = newPaymentId();
        authorization =
                inTransaction(
                                () ->
                                        ledger.recordAuthorization(
                                                new Authorization(
                                                        paymentId,
                                                        merchantId,
                                                        "psp-b",
                                                        100_000,
                                                        Instant.parse("2026-12-20T09:00:00Z"))))
                        .entry();
    }

    @Test
    void aVoidTakesTheHoldBackOutOfUnsettledsPendingTotals() {
        Recorded recorded = inTransaction(() -> ledger.recordVoid(paymentId));

        assertThat(recorded.outcome()).isEqualTo(Recorded.Outcome.POSTED);
        Balance unsettled = inTransaction(() -> ledger.balance(Account.unsettled(merchantId)));
        assertThat(unsettled.pendingDebits()).isZero();
        assertThat(unsettled.pendingCredits()).isZero();
        assertThat(unsettled.posted()).isZero();
    }

    @Test
    void aVoidTakesTheHoldBackOutOfPspClearingsPendingBalanceAndPostsNothing() {
        Account pspClearing = Account.pspClearing("psp-b");
        Balance before = inTransaction(() -> ledger.balance(pspClearing));

        inTransaction(() -> ledger.recordVoid(paymentId));

        Balance after = inTransaction(() -> ledger.balance(pspClearing));
        assertThat(after.pending()).isEqualTo(before.pending() - 100_000);
        assertThat(after.posted()).isEqualTo(before.posted());
    }

    @Test
    void theVoidEntryClosesTheAuthorizationsPendingEntry() {
        Entry entry = inTransaction(() -> ledger.recordVoid(paymentId)).entry();

        assertThat(entry.kind()).isEqualTo(EntryKind.VOID);
        assertThat(entry.businessKey()).isEqualTo("payment:" + paymentId + ":void");
        assertThat(entry.closedPendingEntry()).contains(authorization.id());
        assertThat(entry.lines()).isEqualTo(authorization.lines());
        assertThat(entry.expiresAt()).isEmpty();
        assertThat(entry.sequence()).isGreaterThan(authorization.sequence());
        assertThat(inTransaction(() -> ledger.entry(entry.id()))).contains(entry);
    }

    @Test
    void replayingAVoidReturnsTheVoidAlreadyPosted() {
        Entry first = inTransaction(() -> ledger.recordVoid(paymentId)).entry();

        Recorded replay = inTransaction(() -> ledger.recordVoid(paymentId));

        assertThat(replay.outcome()).isEqualTo(Recorded.Outcome.ALREADY_POSTED);
        assertThat(replay.entry()).isEqualTo(first);
        assertThat(inTransaction(() -> ledger.balance(Account.unsettled(merchantId))).pending())
                .isZero();
    }

    @Test
    void aPaymentWithNoAuthorizationHasNothingToVoid() {
        assertThatThrownBy(() -> inTransaction(() -> ledger.recordVoid(newPaymentId())))
                .isInstanceOf(PendingEntryNotFoundException.class);
    }
}
