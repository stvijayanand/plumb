package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class AccountsTest extends LedgerTestBase {

    @Test
    void platformAccountsExistAfterMigration() {
        for (Account account :
                new Account[] {
                    Account.pspClearing("psp-a"),
                    Account.pspClearing("psp-b"),
                    Account.fboCash(),
                    Account.operatingCash(),
                    Account.platformFeeRevenue(),
                    Account.pspFeeExpense()
                }) {
            assertThat(inTransaction(() -> ledger.balance(account)).account()).isEqualTo(account);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = AccountType.class,
            names = {
                "UNSETTLED",
                "MATURING",
                "AVAILABLE",
                "RISK_RESERVE",
                "PAYOUTS_IN_TRANSIT",
                "DUE_FROM_MERCHANT",
                "MERCHANT_LOSSES"
            })
    void openingMerchantAccountsOpensEachMerchantAccountAtZero(AccountType type) {
        String merchantId = openMerchant();

        Balance balance = inTransaction(() -> ledger.balance(Account.merchant(merchantId, type)));

        assertThat(balance.posted()).isZero();
        assertThat(balance.pending()).isZero();
    }

    @Test
    void openingAMerchantsAccountsAgainChangesNothing() {
        String merchantId = openMerchant();

        inTransaction(() -> ledger.openMerchantAccounts(merchantId));

        assertThat(inTransaction(() -> ledger.balance(Account.unsettled(merchantId))).posted())
                .isZero();
    }

    @Test
    void aMerchantWhoseAccountsAreNotOpenHasNoAccounts() {
        Account unsettled = Account.unsettled(newMerchantId());

        assertThatThrownBy(() -> inTransaction(() -> ledger.balance(unsettled)))
                .isInstanceOf(AccountNotFoundException.class);
    }

    @Test
    void thereIsNoClearingAccountForAnUnknownPsp() {
        assertThatThrownBy(() -> inTransaction(() -> ledger.balance(Account.pspClearing("psp-z"))))
                .isInstanceOf(AccountNotFoundException.class);
    }
}
