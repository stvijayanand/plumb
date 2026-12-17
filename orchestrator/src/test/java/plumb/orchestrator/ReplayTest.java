package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;

/** A create replayed with its idempotency key gets the saved response (ADR 0007, #93). */
class ReplayTest extends OrchestratorTestBase {

    @Test
    void aReplayReturnsTheSavedResponseAndMakesNoSecondPspCall() {
        Merchant merchant = newMerchant("new");
        String key = UUID.randomUUID().toString();
        String body = cardPayment(25_000, "card_ok");
        Http.Response first = createPayment(merchant, key, body);
        String paymentId = first.string("id");
        awaitState(merchant, paymentId, "captured");

        Http.Response replay = createPayment(merchant, key, body);

        // The original response, not the payment's current state.
        assertThat(replay.status()).isEqualTo(first.status());
        assertThat(replay.text()).isEqualTo(first.text());
        assertThat(replay.string("state")).isEqualTo("authorized");
        String attemptId = first.at("attempts").get(0).path("id").asString();
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "captured");
        assertThat(paymentEvents(paymentId)).hasSize(10);
    }

    @Test
    void theSameRequestWithItsPropertiesInAnotherOrderIsAReplay() {
        Merchant merchant = newMerchant("new");
        String key = UUID.randomUUID().toString();
        Http.Response first =
                createPayment(
                        merchant,
                        key,
                        """
                        {"amount":500,"method":"card","pspToken":"card_ok","invoiceReference":"inv-1"}""");

        Http.Response replay =
                createPayment(
                        merchant,
                        key,
                        """
                        {"invoiceReference":"inv-1", "pspToken":"card_ok", "method":"card", "amount":500}""");

        assertThat(replay.text()).isEqualTo(first.text());
    }

    @Test
    void theSameKeyWithAnotherBodyIsRejected() {
        Merchant merchant = newMerchant("new");
        String key = UUID.randomUUID().toString();
        createPayment(merchant, key, cardPayment(500, "card_ok"));

        Http.Response reused = createPayment(merchant, key, cardPayment(600, "card_ok"));

        assertThat(reused.status()).isEqualTo(422);
        assertThat(reused.string("error")).isEqualTo("idempotency_key_reused");
    }

    @Test
    void anotherMerchantsKeyNeverCollides() {
        Merchant one = newMerchant("new");
        Merchant other = newMerchant("new");
        String key = UUID.randomUUID().toString();
        String body = cardPayment(700, "card_ok");

        String first = createPayment(one, key, body).string("id");
        Http.Response second = createPayment(other, key, body);

        assertThat(second.status()).isEqualTo(201);
        assertThat(second.string("id")).isNotEqualTo(first);
    }

    @Test
    void aRequestThatFailsValidationSavesNothing() {
        Merchant merchant = newMerchant("new");
        String key = UUID.randomUUID().toString();

        Http.Response invalid = createPayment(merchant, key, cardPayment(-5, "card_ok"));
        Http.Response fixed = createPayment(merchant, key, cardPayment(500, "card_ok"));

        assertThat(invalid.status()).isEqualTo(400);
        assertThat(invalid.string("reason")).isEqualTo("amount_must_be_positive_cents");
        assertThat(fixed.status()).isEqualTo(201);
    }
}
