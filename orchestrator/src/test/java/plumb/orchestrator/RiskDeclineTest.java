package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * A risk decline (#99, ADR 0010): the payment ends <i>declined</i> before any PSP call, and the
 * merchant is told only {@code risk_declined}, never why (ADR 0011).
 */
class RiskDeclineTest extends OrchestratorTestBase {

    @Test
    void aDeclinedCardPaymentEndsDeclinedWithNoPspCallAndAGenericReason() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.DECLINE));
        String key = UUID.randomUUID().toString();
        String body = cardPayment(25_000, "card_ok");

        Http.Response declined = createPayment(merchant, key, body);

        assertThat(declined.status()).as(declined.text()).isEqualTo(402);
        assertThat(declined.string("error")).isEqualTo("risk_declined");
        assertThat(declined.body().has("reason")).isFalse();
        String paymentId = declined.string("paymentId");
        Http.Response payment = getPayment(merchant, paymentId);
        assertThat(payment.string("state")).isEqualTo("declined");
        JsonNode attempt = payment.at("attempts").get(0);
        assertThat(attempt.path("state").asString()).isEqualTo("declined");
        assertThat(attempt.path("riskOutcome").path("value").asString()).isEqualTo("decline");
        assertThat(attempt.path("riskOutcome").path("fallback").asBoolean()).isFalse();
        String attemptId = attempt.path("id").asString();
        assertThat(Simulators.PSP_A.admin().facts(attemptId)).isEmpty();
        assertThat(ledgerEvents(merchant.id())).isEmpty();
        assertThat(paymentEvents(paymentId))
                .extracting(e -> e.payload().path("state").asString())
                .containsExactly("created", "created", "declined", "declined");
        // A business 4xx is saved and replayed (ADR 0007), without asking risk again.
        assertThat(createPayment(merchant, key, body).text()).isEqualTo(declined.text());
        assertThat(risk.requests(merchant.id())).hasSize(1);
    }

    @Test
    void aDeclinedAchPaymentEndsDeclinedWithNoPspCall() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.DECLINE));

        Http.Response declined =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(25_000, "bank_ok"));

        assertThat(declined.status()).as(declined.text()).isEqualTo(402);
        assertThat(declined.string("error")).isEqualTo("risk_declined");
        Http.Response payment = getPayment(merchant, declined.string("paymentId"));
        assertThat(payment.string("state")).isEqualTo("declined");
        String attemptId = payment.at("attempts").get(0).path("id").asString();
        assertThat(Simulators.PSP_A.admin().facts(attemptId)).isEmpty();
    }
}
