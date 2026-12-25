package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import plumb.outbox.OutboxEvent;

/** Payer and payment-method context on a payment (#151): validated, stored, shown, evented, sent to risk. */
class PayerContextTest extends OrchestratorTestBase {

    @Autowired JdbcClient jdbc;

    private static String card(String extra) {
        return "{\"amount\":5000,\"method\":\"card\",\"pspToken\":\"card_ok\",\"invoiceReference\":\"inv-1\"" + extra + "}";
    }

    @Test
    void invalidContextIs400AndSavesNothing() {
        Merchant merchant = newMerchant("new");
        List<String> bad =
                List.of(
                        ",\"payer\":{\"country\":\"XX\"}",
                        ",\"payer\":{\"country\":\"us\"}",
                        ",\"payer\":{\"country\":\"USA\"}",
                        ",\"payer\":{\"ip\":\"999.1.1.1\"}",
                        ",\"payer\":{\"ip\":\"not-an-ip\"}",
                        ",\"payer\":{\"ip\":\"1::2::3\"}",
                        ",\"payer\":{\"reference\":\"" + "r".repeat(129) + "\"}",
                        ",\"payer\":{\"reference\":\"\"}",
                        ",\"payer\":{\"reference\":5}",
                        ",\"payer\":{\"other\":\"x\"}",
                        ",\"payer\":\"x\"",
                        ",\"payer\":null",
                        ",\"payment_method\":{\"fingerprint\":\"" + "f".repeat(129) + "\"}",
                        ",\"payment_method\":{\"country\":\"ZZ\"}",
                        ",\"payment_method\":[]");
        for (String extra : bad) {
            Http.Response response = createPayment(merchant, UUID.randomUUID().toString(), card(extra));
            assertThat(response.status()).as(extra).isEqualTo(400);
        }
        assertThat(jdbc.sql("SELECT count(*) FROM payment WHERE merchant_id = ?").param(merchant.id()).query(Long.class).single())
                .isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_record WHERE merchant_id = ?").param(merchant.id()).query(Long.class).single())
                .isZero();
    }

    @Test
    void validContextIsStoredAndShownAsSentAndIpv6Works() {
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(
                        merchant,
                        UUID.randomUUID().toString(),
                        card(
                                ",\"payer\":{\"reference\":\"acct-9\",\"country\":\"US\",\"ip\":\"2001:db8::1\"},"
                                        + "\"payment_method\":{\"fingerprint\":\"fp-1\",\"country\":\"GB\"}"));
        assertThat(created.status()).isEqualTo(201);
        for (Http.Response r : List.of(created, getPayment(merchant, created.string("id")))) {
            assertThat(r.string("payer", "reference")).isEqualTo("acct-9");
            assertThat(r.string("payer", "country")).isEqualTo("US");
            assertThat(r.string("payer", "ip")).isEqualTo("2001:db8::1");
            assertThat(r.string("payment_method", "fingerprint")).isEqualTo("fp-1");
            assertThat(r.string("payment_method", "country")).isEqualTo("GB");
        }
    }

    @Test
    void aPaymentWithoutContextShowsNeitherObject() {
        Merchant merchant = newMerchant("new");
        Http.Response created = createPayment(merchant, UUID.randomUUID().toString(), cardPayment(5_000, "card_ok"));
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.text()).doesNotContain("payer", "payment_method");
        List<OutboxEvent> updates = paymentEvents(created.string("id")).stream().filter(e -> e.type().equals("payment.updated")).toList();
        assertThat(updates).isNotEmpty().allSatisfy(e -> {
            assertThat(e.schemaVersion()).isEqualTo(3);
            assertThat(e.payload().has("payer")).isFalse();
            assertThat(e.payload().has("payment_method")).isFalse();
        });
    }

    @Test
    void theContextIsPartOfTheIdempotencyRequestHash() {
        Merchant merchant = newMerchant("new");
        String key = UUID.randomUUID().toString();
        String withUs = card(",\"payer\":{\"country\":\"US\"}");
        assertThat(createPayment(merchant, key, withUs).status()).isEqualTo(201);
        assertThat(createPayment(merchant, key, withUs).status()).isEqualTo(201);

        Http.Response other = createPayment(merchant, key, card(",\"payer\":{\"country\":\"CA\"}"));
        assertThat(other.status()).isEqualTo(422);
        assertThat(other.string("error")).isEqualTo("idempotency_key_reused");
        assertThat(createPayment(merchant, key, card(",\"payment_method\":{\"fingerprint\":\"x\"}")).status()).isEqualTo(422);
        assertThat(createPayment(merchant, key, card("")).status()).isEqualTo(422);
    }

    @Test
    void paymentUpdatedV3CarriesTheContextInSnakeCase() {
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(
                        merchant,
                        UUID.randomUUID().toString(),
                        card(",\"payer\":{\"reference\":\"acct-9\",\"country\":\"US\",\"ip\":\"203.0.113.7\"},\"payment_method\":{\"fingerprint\":\"fp-1\",\"country\":\"GB\"}"));
        List<OutboxEvent> updates = paymentEvents(created.string("id")).stream().filter(e -> e.type().equals("payment.updated")).toList();
        assertThat(updates).isNotEmpty().allSatisfy(e -> {
            assertThat(e.schemaVersion()).isEqualTo(3);
            assertThat(e.payload().path("payer").path("reference").asString()).isEqualTo("acct-9");
            assertThat(e.payload().path("payer").path("ip").asString()).isEqualTo("203.0.113.7");
            assertThat(e.payload().path("payment_method").path("fingerprint").asString()).isEqualTo("fp-1");
            assertThat(e.payload().path("payment_method").path("country").asString()).isEqualTo("GB");
        });
    }

    @Test
    void theRiskRequestCarriesTheContextAndAchDropsTheMethodCountry() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.APPROVE));
        createPayment(
                merchant,
                UUID.randomUUID().toString(),
                card(",\"payer\":{\"reference\":\"acct-9\",\"country\":\"US\"},\"payment_method\":{\"fingerprint\":\"fp-1\",\"country\":\"GB\"}"));
        createPayment(
                merchant,
                UUID.randomUUID().toString(),
                "{\"amount\":5000,\"method\":\"ach\",\"pspToken\":\"bank_ok\",\"invoiceReference\":\"inv-2\","
                        + "\"payment_method\":{\"fingerprint\":\"fp-2\",\"country\":\"GB\"}}");
        createPayment(merchant, UUID.randomUUID().toString(), cardPayment(5_000, "card_ok"));

        List<RiskClient.RiskRequest> requests = risk.requests(merchant.id());
        assertThat(requests).hasSize(3);
        assertThat(requests.get(0).payer()).isEqualTo(new PayerContext.Payer("acct-9", "US", null));
        assertThat(requests.get(0).paymentMethod()).isEqualTo(new PayerContext.PaymentMethod("fp-1", "GB"));
        assertThat(requests.get(1).paymentMethod()).isEqualTo(new PayerContext.PaymentMethod("fp-2", null));
        assertThat(requests.get(2).payer()).isNull();
        assertThat(requests.get(2).paymentMethod()).isNull();
    }
}
