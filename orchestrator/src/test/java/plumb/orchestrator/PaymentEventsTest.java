package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import plumb.outbox.OutboxEvent;

/**
 * Every change writes a {@code payments} event, a fat snapshot whose {@code aggregate_version} is
 * the payment's version, and every ledger entry its {@code ledger.entries} event (#93).
 */
class PaymentEventsTest extends OrchestratorTestBase {

    @Test
    void everyChangeToThePaymentOrItsAttemptIsAnEvent() {
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(100_000, "card_ok"))
                        .string("id");
        awaitState(merchant, paymentId, "captured");

        List<OutboxEvent> events = paymentEvents(paymentId);

        assertThat(events)
                .extracting(e -> e.type() + " " + e.payload().path("transition").path("from").asString("-") + "→" + e.payload().path("state").asString())
                .containsExactly(
                        "attempt.updated -→created",
                        "payment.updated -→created",
                        "attempt.updated created→authorizing",
                        "payment.updated created→authorizing",
                        "attempt.updated authorizing→authorized",
                        "payment.updated authorizing→authorized",
                        "attempt.updated authorized→capturing",
                        "payment.updated authorized→capturing",
                        "attempt.updated capturing→captured",
                        "payment.updated capturing→captured");
        for (OutboxEvent event : events) {
            assertThat(event.topic()).isEqualTo("payments");
            assertThat(event.key()).isEqualTo(paymentId);
            assertThat(event.payload().path("version").asLong()).isEqualTo(event.aggregateVersion());
            assertThat(event.payload().path("payment_id").asString()).isEqualTo(paymentId);
        }
        assertThat(events).extracting(OutboxEvent::aggregateVersion).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
    }

    @Test
    void theSnapshotsCarryTheRiskOutcomePspAndAmounts() {
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(100_000, "card_ok"))
                        .string("id");
        awaitState(merchant, paymentId, "captured");

        List<OutboxEvent> events = paymentEvents(paymentId);
        OutboxEvent lastAttempt = events.get(8);
        OutboxEvent lastPayment = events.get(9);

        assertThat(lastAttempt.payload().path("psp").asString()).isEqualTo("psp-a");
        assertThat(lastAttempt.payload().path("risk_outcome").path("value").asString()).isEqualTo("approve");
        assertThat(lastAttempt.payload().path("risk_outcome").path("fallback").asBoolean()).isFalse();
        assertThat(lastAttempt.payload().path("amounts").path("captured").asLong()).isEqualTo(100_000);
        assertThat(lastPayment.payload().path("merchant_id").asString()).isEqualTo(merchant.id());
        assertThat(lastPayment.payload().path("amounts").path("authorized").asLong()).isEqualTo(100_000);
        assertThat(lastPayment.payload().path("amounts").path("captured").asLong()).isEqualTo(100_000);
        assertThat(lastPayment.payload().path("invoice_reference").asString()).startsWith("inv-");
    }

    @Test
    void theLedgerWritesAnEventForEachEntry() {
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(100_000, "card_ok"))
                        .string("id");
        awaitState(merchant, paymentId, "captured");

        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.topic() + " " + e.payload().path("business_key").asString())
                .containsExactly(
                        "ledger.entries payment:" + paymentId + ":authorization",
                        "ledger.entries payment:" + paymentId + ":capture");
    }
}
