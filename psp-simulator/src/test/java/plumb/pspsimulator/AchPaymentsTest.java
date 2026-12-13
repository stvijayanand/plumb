package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;
import static plumb.pspsimulator.CardPaymentsTest.assertRejected;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import plumb.pspsimulator.SimulatorInstance.Response;

/** ACH timing: the clock starts on Monday 2027-01-04 at 15:00 UTC; processing is 2 business days. */
class AchPaymentsTest extends SharedSimulatorTest {

    @Test
    void submitReturnsProcessing() {
        String attempt = attempt();

        Response r = psp.submit(attempt, 50_000, "bank_ok");

        assertThat(r.status()).isEqualTo(202);
        assertThat(r.text("payment", "method")).isEqualTo("ach");
        assertThat(r.text("payment", "state")).isEqualTo("processing");
        assertThat(r.text("fact", "type")).isEqualTo("debit_processing");
    }

    @Test
    void theDebitSucceedsTwoWholeBusinessDaysAfterSubmit() {
        String attempt = attempt();
        psp.submit(attempt, 50_000, "bank_ok"); // Monday 15:00

        psp.setClock(Instant.parse("2027-01-06T14:59:59Z"));
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("processing");

        psp.setClock(Instant.parse("2027-01-06T15:00:00Z")); // Wednesday 15:00
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("succeeded");

        WebhookReceiver.Delivery succeeded = receiver.awaitAcknowledged(attempt, 2).get(1);
        assertThat(succeeded.type()).isEqualTo("debit_succeeded");
        assertThat(succeeded.fact().path("occurredAt").asString()).isEqualTo("2027-01-06T15:00:00Z");
    }

    @Test
    void weekendsAreNotBusinessDays() {
        psp.setClock(Instant.parse("2027-01-08T15:00:00Z")); // Friday
        String attempt = attempt();
        psp.submit(attempt, 50_000, "bank_ok");

        psp.setClock(Instant.parse("2027-01-12T14:59:59Z")); // Tuesday
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("processing");

        psp.setClock(Instant.parse("2027-01-12T15:00:00Z"));
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("succeeded");
    }

    @Test
    void aWeekendSubmitCountsFromTheStartOfMonday() {
        psp.setClock(Instant.parse("2027-01-09T10:00:00Z")); // Saturday
        String attempt = attempt();
        psp.submit(attempt, 50_000, "bank_ok");

        psp.setClock(Instant.parse("2027-01-12T23:59:59Z")); // Tuesday
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("processing");

        psp.setClock(Instant.parse("2027-01-13T00:00:00Z")); // Wednesday
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("succeeded");
    }

    @Test
    void cancelsOnTheBusinessDayOfSubmit() {
        String attempt = attempt();
        psp.submit(attempt, 50_000, "bank_ok");
        psp.setClock(Instant.parse("2027-01-04T23:59:59Z"));

        Response r = psp.cancel(attempt);

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.text("payment", "state")).isEqualTo("canceled");
        assertThat(r.text("fact", "type")).isEqualTo("canceled");

        psp.advance("P7D");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("canceled");
    }

    @Test
    void aCancelAfterTheSubmitBusinessDayIsTooLate() {
        String attempt = attempt();
        psp.submit(attempt, 50_000, "bank_ok");
        psp.setClock(Instant.parse("2027-01-05T00:00:00Z"));

        assertRejected(psp.cancel(attempt), "too_late_to_cancel");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("processing");
    }

    @Test
    void aFridaySubmitCannotBeCanceledAtTheWeekend() {
        psp.setClock(Instant.parse("2027-01-08T15:00:00Z")); // Friday
        String attempt = attempt();
        psp.submit(attempt, 50_000, "bank_ok");
        psp.setClock(Instant.parse("2027-01-09T10:00:00Z")); // Saturday

        assertRejected(psp.cancel(attempt), "too_late_to_cancel");
    }
}
