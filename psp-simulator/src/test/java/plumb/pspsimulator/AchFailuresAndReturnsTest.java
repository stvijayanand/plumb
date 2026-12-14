package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;
import static plumb.pspsimulator.CardPaymentsTest.assertRejected;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import plumb.pspsimulator.WebhookReceiver.Delivery;

/**
 * ACH failures before success, returns after it, and a refund failing after success. The clock
 * starts Monday 15:00; a failing debit fails after 1 business day, a return or refund failure comes
 * 2 business days after the success.
 */
class AchFailuresAndReturnsTest extends SharedSimulatorTest {

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "R01, insufficient_funds",
        "R02, other",
        "R03, other",
        "R04, other",
        "R10, unauthorized",
        "R29, unauthorized"
    })
    void aFailingDebitFailsTheNextBusinessDayWithItsCode(String code, String category) {
        String attempt = attempt();
        psp.submit(attempt, 50_000, "bank_debit_failed_" + code.toLowerCase(java.util.Locale.ROOT));

        psp.setClock(Instant.parse("2027-01-05T14:59:59Z"));
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("processing");
        psp.setClock(Instant.parse("2027-01-05T15:00:00Z"));

        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("failed");
        Delivery failed = receiver.awaitAcknowledged(attempt, 2).get(1);
        assertThat(failed.type()).isEqualTo("debit_failed");
        assertThat(failed.fact().path("pspCode").asString()).isEqualTo(code);
        assertThat(failed.fact().path("returnCategory").asString()).isEqualTo(category);

        psp.advance("P7D");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("failed");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "R01, insufficient_funds",
        "R02, other",
        "R03, other",
        "R04, other",
        "R10, unauthorized",
        "R29, unauthorized"
    })
    void aReturnedDebitSucceedsThenReturnsWithItsCode(String code, String category) {
        String attempt = attempt();
        psp.submit(attempt, 50_000, "bank_returned_" + code.toLowerCase(java.util.Locale.ROOT));

        psp.setClock(Instant.parse("2027-01-06T15:00:00Z")); // Wednesday: succeeded
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("succeeded");
        psp.setClock(Instant.parse("2027-01-08T14:59:59Z"));
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("succeeded");
        psp.setClock(Instant.parse("2027-01-08T15:00:00Z")); // Friday: returned

        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("returned");
        List<Delivery> facts = receiver.awaitAcknowledged(attempt, 3);
        assertThat(facts).extracting(Delivery::type).containsExactly("debit_processing", "debit_succeeded", "return");
        assertThat(facts.get(2).fact().path("pspCode").asString()).isEqualTo(code);
        assertThat(facts.get(2).fact().path("returnCategory").asString()).isEqualTo(category);
    }

    @Test
    void oneAdvanceAppliesTheSuccessAndTheReturnInOrder() {
        String attempt = attempt();
        psp.submit(attempt, 50_000, "bank_returned_r29");

        psp.advance("P14D");

        assertThat(receiver.awaitAcknowledged(attempt, 3))
                .extracting(Delivery::type)
                .containsExactly("debit_processing", "debit_succeeded", "return");
    }

    @Test
    void aFailingDebitCanStillBeCanceledOnItsSubmitDay() {
        String attempt = attempt();
        psp.submit(attempt, 50_000, "bank_debit_failed_r01");

        assertThat(psp.cancel(attempt).text("payment", "state")).isEqualTo("canceled");
        psp.advance("P7D");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("canceled");
    }

    @Test
    void aReturnedDebitCannotBeRefunded() {
        String attempt = attempt();
        psp.submit(attempt, 50_000, "bank_returned_r01");
        psp.advance("P14D");

        assertRejected(psp.refund(refundId(), attempt, 50_000), "debit_returned");
    }

    @Test
    void aFailedDebitCannotBeCanceledOrRefunded() {
        String attempt = attempt();
        psp.submit(attempt, 50_000, "bank_debit_failed_r02");
        psp.advance("P1D");

        assertRejected(psp.cancel(attempt), "debit_failed");
        assertRejected(psp.refund(refundId(), attempt, 50_000), "debit_not_succeeded");
    }

    @Test
    void anAchRefundFailsAfterSucceeding() {
        String attempt = attempt();
        String refund = refundId();
        psp.submit(attempt, 50_000, "bank_refund_failed_after_success");
        psp.advance("P3D"); // Thursday 15:00: debit succeeded
        psp.refund(refund, attempt, 50_000);

        psp.setClock(Instant.parse("2027-01-11T15:00:00Z")); // Monday: refund succeeded
        assertThat(psp.refundStatus(refund).text("refund", "state")).isEqualTo("succeeded");
        assertThat(psp.payment(attempt).number("payment", "refundedAmount")).isEqualTo(50_000);
        psp.setClock(Instant.parse("2027-01-13T15:00:00Z")); // Wednesday: refund failed

        assertThat(psp.refundStatus(refund).text("refund", "state")).isEqualTo("failed");
        assertThat(psp.payment(attempt).number("payment", "refundedAmount")).isZero();
        assertThat(receiver.awaitAcknowledged(attempt, 5))
                .extracting(Delivery::type)
                .containsExactly(
                        "debit_processing", "debit_succeeded", "refund_pending", "refund_succeeded", "refund_failed");
    }
}
