package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import plumb.pspsimulator.SimulatorInstance.Response;

class QueriesTest extends SharedSimulatorTest {

    @Test
    void queriesAPaymentByAttemptId() {
        String attempt = attempt();
        String reference = psp.authorize(attempt, 10_000, "card_ok").text("payment", "pspReference");
        psp.capture(attempt, 6_000);

        Response r = psp.payment(attempt);

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.text("psp")).isEqualTo("psp-a");
        assertThat(r.text("payment", "state")).isEqualTo("captured");
        assertThat(r.text("payment", "pspReference")).isEqualTo(reference);
        assertThat(r.number("payment", "amount")).isEqualTo(10_000);
        assertThat(r.number("payment", "capturedAmount")).isEqualTo(6_000);
        assertThat(r.at("fact").isMissingNode()).isTrue();
    }

    /**
     * #119: a query answers every fact the PSP has emitted about the payment so far, in order, the
     * same facts its webhooks carry, so a client can recover one whose webhook was lost.
     */
    @Test
    void aPaymentQueryAnswersThePaymentsFactsInOrderEvenOnesWhoseWebhookWasDropped() {
        psp.setChaos("{\"seed\":1,\"dropWebhookRate\":1.0}");
        String attempt = attempt();
        String processing = psp.submit(attempt, 10_000, "bank_returned_r10").text("fact", "eventId");
        psp.advance("P3D");
        psp.advance("P3D");

        Response r = psp.payment(attempt);

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.text("payment", "state")).isEqualTo("returned");
        assertThat(r.at("facts").valueStream().map(f -> f.path("type").asString()))
                .containsExactly("debit_processing", "debit_succeeded", "return");
        assertThat(r.at("facts").get(0).path("eventId").asString()).isEqualTo(processing);
        assertThat(r.at("facts").get(2).path("pspCode").asString()).isEqualTo("R10");
        assertThat(r.at("facts").get(2).path("occurredAt").asString()).isNotBlank();
    }

    @Test
    void aPaymentQueryLeavesOutItsRefundsFacts() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");
        psp.capture(attempt, 10_000);
        psp.refund(refundId(), attempt, 4_000);

        Response r = psp.payment(attempt);

        assertThat(r.at("facts").valueStream().map(f -> f.path("type").asString()))
                .containsExactly("authorized", "captured");
    }

    @Test
    void aRefundQueryAnswersTheRefundsFactsInOrder() {
        String attempt = attempt();
        psp.submit(attempt, 10_000, "bank_ok");
        psp.advance("P3D");
        String refundId = refundId();
        psp.refund(refundId, attempt, 10_000);
        psp.advance("P5D");

        Response r = psp.refundStatus(refundId);

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.text("refund", "state")).isEqualTo("succeeded");
        assertThat(r.at("facts").valueStream().map(f -> f.path("type").asString()))
                .containsExactly("refund_pending", "refund_succeeded");
        assertThat(r.at("facts").get(1).path("refundId").asString()).isEqualTo(refundId);
    }

    @Test
    void answersNoRecordForAnAttemptItHasNeverSeen() {
        Response r = psp.payment(attempt());

        assertThat(r.status()).isEqualTo(404);
        assertThat(r.text("error")).isEqualTo("no_record");
        assertThat(r.text("psp")).isEqualTo("psp-a");
    }

    @Test
    void answersNoRecordForARefundItHasNeverSeen() {
        Response r = psp.refundStatus(refundId());

        assertThat(r.status()).isEqualTo(404);
        assertThat(r.text("error")).isEqualTo("no_record");
    }

    @Test
    void anUnknownRouteIsA404WithoutNoRecord() {
        Response r = psp.get("/v1/no-such-thing");

        assertThat(r.status()).isEqualTo(404);
        assertThat(r.text("error")).isNotEqualTo("no_record");
    }

    @Test
    void cardCapabilities() {
        Response r = psp.get("/v1/capabilities/card");

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.at("partialCapture").asBoolean()).isTrue();
        assertThat(r.at("partialRefund").asBoolean()).isTrue();
        assertThat(r.text("cancelWindow")).isEqualTo("none");
    }

    @Test
    void achCapabilities() {
        Response r = psp.get("/v1/capabilities/ach");

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.at("partialCapture").isNull()).as("not applicable").isTrue();
        assertThat(r.at("partialRefund").asBoolean()).isFalse();
        assertThat(r.text("cancelWindow")).isEqualTo("end_of_submit_business_day");
    }

    @Test
    void reportsItsHealth() {
        Response r = psp.get("/actuator/health");

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.text("status")).isEqualTo("UP");
    }
}
