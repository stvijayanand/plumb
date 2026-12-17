package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Merchant-facing endpoints take a merchant's API key, and writes an idempotency key (#93). */
class AuthenticationTest extends OrchestratorTestBase {

    @Test
    void aRequestWithoutAnApiKeyIsUnauthorized() {
        Http.Response response =
                http().post(
                                "/payments",
                                Map.of("Idempotency-Key", UUID.randomUUID().toString()),
                                cardPayment(10_000, "card_ok"));

        assertThat(response.status()).isEqualTo(401);
        assertThat(response.string("error")).isEqualTo("unauthorized");
    }

    @Test
    void aRequestWithAnUnknownApiKeyIsUnauthorized() {
        Merchant impostor = new Merchant("merchant-" + UUID.randomUUID(), "sk_test_unknown");

        assertThat(createPayment(impostor, UUID.randomUUID().toString(), cardPayment(10_000, "card_ok")).status())
                .isEqualTo(401);
        assertThat(getPayment(impostor, UUID.randomUUID().toString()).status()).isEqualTo(401);
    }

    @Test
    void aCreateWithoutAnIdempotencyKeyIsABadRequest() {
        Merchant merchant = newMerchant("new");

        Http.Response response = http().post("/payments", merchant.auth(), cardPayment(10_000, "card_ok"));

        assertThat(response.status()).isEqualTo(400);
        assertThat(response.string("reason")).isEqualTo("idempotency_key_required");
    }

    @Test
    void aMerchantCannotReadAnotherMerchantsPayment() {
        Merchant owner = newMerchant("new");
        Merchant other = newMerchant("new");
        String paymentId =
                createPayment(owner, UUID.randomUUID().toString(), cardPayment(10_000, "card_ok"))
                        .string("id");

        assertThat(getPayment(other, paymentId).status()).isEqualTo(404);
        assertThat(getPayment(owner, paymentId).status()).isEqualTo(200);
    }
}
