package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Card authorization: a pending entry, Dr PSP clearing / Cr unsettled, gross (design doc §4). */
class AuthorizationTest extends LedgerTestBase {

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
    void anAuthorizationShowsInUnsettledsPendingTotalsOnly() {
        Recorded recorded = inTransaction(() -> ledger.recordAuthorization(authorization));

        assertThat(recorded.outcome()).isEqualTo(Recorded.Outcome.POSTED);
        Balance unsettled = inTransaction(() -> ledger.balance(Account.unsettled(merchantId)));
        assertThat(unsettled.pendingCredits()).isEqualTo(100_000);
        assertThat(unsettled.pending()).isEqualTo(100_000);
        assertThat(unsettled.posted()).isZero();
    }

    @Test
    void anAuthorizationLeavesEveryPostedBalanceUnchanged() {
        List<Account> accounts =
                List.of(
                        Account.pspClearing("psp-a"),
                        Account.fboCash(),
                        Account.platformFeeRevenue(),
                        Account.pspFeeExpense(),
                        Account.unsettled(merchantId),
                        Account.merchant(merchantId, AccountType.AVAILABLE));
        List<Long> before = postedBalances(accounts);

        inTransaction(() -> ledger.recordAuthorization(authorization));

        assertThat(postedBalances(accounts)).isEqualTo(before);
    }

    @Test
    void anAuthorizationIsInPspClearingsPendingBalance() {
        Account pspClearing = Account.pspClearing("psp-a");
        long before = inTransaction(() -> ledger.balance(pspClearing)).pending();

        inTransaction(() -> ledger.recordAuthorization(authorization));

        assertThat(inTransaction(() -> ledger.balance(pspClearing)).pending())
                .isEqualTo(before + 100_000);
    }

    @Test
    void theEntryIsAPendingDebitOfPspClearingAndCreditOfUnsettled() {
        Recorded recorded = inTransaction(() -> ledger.recordAuthorization(authorization));

        Entry entry = recorded.entry();
        assertThat(entry.kind()).isEqualTo(EntryKind.AUTHORIZATION);
        assertThat(entry.businessKey()).isEqualTo("payment:" + paymentId + ":authorization");
        assertThat(entry.lines())
                .containsExactlyInAnyOrder(
                        new Line(Account.pspClearing("psp-a"), Side.DEBIT, 100_000),
                        new Line(Account.unsettled(merchantId), Side.CREDIT, 100_000));
        assertThat(entry.closedPendingEntry()).isEmpty();
    }

    @Test
    void thePendingEntryExpiresAGracePeriodAfterThePspsAuthorizationExpiry() {
        Entry entry = inTransaction(() -> ledger.recordAuthorization(authorization)).entry();

        // The test application sets the grace period to 30 minutes.
        assertThat(entry.expiresAt()).contains(Instant.parse("2026-12-20T09:30:00Z"));
    }

    @Test
    void anEntryReadByIdIsTheEntryRecorded() {
        Entry recorded = inTransaction(() -> ledger.recordAuthorization(authorization)).entry();

        assertThat(inTransaction(() -> ledger.entry(recorded.id()))).contains(recorded);
    }

    @Test
    void eachEntryTakesALaterValueFromTheEntrySequence() {
        Entry first = inTransaction(() -> ledger.recordAuthorization(authorization)).entry();
        Entry second =
                inTransaction(
                                () ->
                                        ledger.recordAuthorization(
                                                new Authorization(
                                                        newPaymentId(),
                                                        merchantId,
                                                        "psp-b",
                                                        500,
                                                        PSP_EXPIRY)))
                        .entry();

        assertThat(second.sequence()).isGreaterThan(first.sequence());
    }

    @Test
    void anAuthorizationForAMerchantWithoutAccountsIsRefused() {
        Authorization unknownMerchant =
                new Authorization(paymentId, newMerchantId(), "psp-a", 100_000, PSP_EXPIRY);

        assertThatThrownBy(() -> inTransaction(() -> ledger.recordAuthorization(unknownMerchant)))
                .isInstanceOf(AccountNotFoundException.class);
    }

    @Test
    void anAuthorizationMustBeForAPositiveAmountOfCents() {
        assertThatThrownBy(
                        () -> new Authorization(paymentId, merchantId, "psp-a", 0, PSP_EXPIRY))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private List<Long> postedBalances(List<Account> accounts) {
        return accounts.stream()
                .map(account -> inTransaction(() -> ledger.balance(account)).posted())
                .toList();
    }
}
