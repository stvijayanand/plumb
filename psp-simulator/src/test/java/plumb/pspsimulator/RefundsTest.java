package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;
import static plumb.pspsimulator.CardPaymentsTest.assertRejected;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import plumb.pspsimulator.SimulatorInstance.Response;

class RefundsTest extends SharedSimulatorTest {

    @Test
    void refundsACardPaymentInPartsUpToTheCapturedAmount() {
        String attempt = capturedCard(10_000, 8_000);

        Response first = psp.refund(refundId(), attempt, 5_000);
        Response second = psp.refund(refundId(), attempt, 3_000);

        assertThat(first.status()).isEqualTo(200);
        assertThat(first.text("refund", "state")).isEqualTo("succeeded");
        assertThat(first.text("fact", "type")).isEqualTo("refund_succeeded");
        assertThat(second.status()).isEqualTo(200);
        assertThat(psp.payment(attempt).number("payment", "refundedAmount")).isEqualTo(8_000);
    }

    @Test
    void rejectsACardRefundAboveWhatIsLeft() {
        String attempt = capturedCard(10_000, 8_000);
        psp.refund(refundId(), attempt, 5_000);
        String over = refundId();

        assertRejected(psp.refund(over, attempt, 3_001), "refund_exceeds_captured");
        assertThat(psp.refundStatus(over).status()).isEqualTo(404);
        assertThat(psp.payment(attempt).number("payment", "refundedAmount")).isEqualTo(5_000);
    }

    @Test
    void rejectsACardRefundBeforeCapture() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");

        assertRejected(psp.refund(refundId(), attempt, 100), "not_captured");
    }

    @Test
    void refundsASucceededAchDebitInFullPendingForTheProcessingPeriod() {
        String attempt = succeededAch(50_000);
        String refund = refundId();

        Response r = psp.refund(refund, attempt, 50_000);

        assertThat(r.status()).isEqualTo(202);
        assertThat(r.text("refund", "state")).isEqualTo("pending");
        assertThat(r.text("fact", "type")).isEqualTo("refund_pending");

        // Refunded on Thursday at 15:00: due two business days later, Monday at 15:00.
        psp.setClock(Instant.parse("2027-01-11T14:59:59Z"));
        assertThat(psp.refundStatus(refund).text("refund", "state")).isEqualTo("pending");
        psp.setClock(Instant.parse("2027-01-11T15:00:00Z"));
        Response done = psp.refundStatus(refund);
        assertThat(done.text("refund", "state")).isEqualTo("succeeded");
        assertThat(done.text("refund", "attemptId")).isEqualTo(attempt);

        assertThat(receiver.awaitAcknowledged(attempt, 4))
                .extracting(WebhookReceiver.Delivery::type)
                .containsExactly("debit_processing", "debit_succeeded", "refund_pending", "refund_succeeded");
    }

    @Test
    void rejectsAPartialAchRefund() {
        String attempt = succeededAch(50_000);

        assertRejected(psp.refund(refundId(), attempt, 49_999), "partial_refund_not_supported");
    }

    @Test
    void refundsAnAchDebitOnlyOnce() {
        String attempt = succeededAch(50_000);
        psp.refund(refundId(), attempt, 50_000);

        assertRejected(psp.refund(refundId(), attempt, 50_000), "already_refunded");
    }

    @Test
    void rejectsAnAchRefundBeforeTheDebitSucceeds() {
        String attempt = attempt();
        psp.submit(attempt, 50_000, "bank_ok");

        assertRejected(psp.refund(refundId(), attempt, 50_000), "debit_not_succeeded");
    }

    private String capturedCard(long authorized, long captured) {
        String attempt = attempt();
        psp.authorize(attempt, authorized, "card_ok");
        psp.capture(attempt, captured);
        return attempt;
    }

    private String succeededAch(long amount) {
        String attempt = attempt();
        psp.submit(attempt, amount, "bank_ok");
        psp.advance("P3D");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("succeeded");
        return attempt;
    }
}
