package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import plumb.ledger.Account;
import plumb.ledger.AccountType;
import plumb.ledger.Balance;

/** Creating merchants through the admin API (#93). */
class MerchantsTest extends OrchestratorTestBase {

    @Test
    void aNewMerchantHasItsLedgerAccountsOpen() {
        Merchant merchant = newMerchant("new");

        for (AccountType type : AccountType.values()) {
            if (type.owner() == AccountType.Owner.MERCHANT) {
                Balance balance =
                        transactions.execute(
                                status -> ledger.balance(Account.merchant(merchant.id(), type)));
                assertThat(balance.posted()).as(type.name()).isZero();
            }
        }
    }

    @Test
    void creatingAMerchantTwiceChangesNothing() {
        String merchantId = "merchant-" + UUID.randomUUID();
        String firstKey = "sk_test_" + UUID.randomUUID();
        assertThat(createMerchant(merchantId, "new", firstKey).status()).isEqualTo(201);

        Http.Response again = createMerchant(merchantId, "established", "sk_test_" + UUID.randomUUID());

        assertThat(again.status()).isEqualTo(200);
        assertThat(again.string("merchantId")).isEqualTo(merchantId);
        assertThat(again.string("tier")).isEqualTo("new");
        assertThat(again.at("apiKey").isMissingNode()).isTrue();
        // The first key still authenticates.
        assertThat(http().get("/payments/" + UUID.randomUUID(), new Merchant(merchantId, firstKey).auth()).status())
                .isEqualTo(404);
    }

    @Test
    void anUnknownTierIsRejected() {
        Http.Response response =
                createMerchant("merchant-" + UUID.randomUUID(), "platinum", "sk_test_" + UUID.randomUUID());

        assertThat(response.status()).isEqualTo(400);
        assertThat(response.string("error")).isEqualTo("invalid_request");
    }
}
