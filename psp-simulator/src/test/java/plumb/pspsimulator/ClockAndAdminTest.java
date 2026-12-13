package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;
import static plumb.pspsimulator.CardPaymentsTest.assertInvalid;
import static plumb.pspsimulator.CardPaymentsTest.assertRejected;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import plumb.pspsimulator.SimulatorInstance.Response;
import tools.jackson.databind.JsonNode;

class ClockAndAdminTest extends SharedSimulatorTest {

    @Test
    void theClockStartsWhereConfigured() {
        Response r = psp.clock();

        assertThat(r.text("psp")).isEqualTo("psp-a");
        assertThat(r.text("now")).isEqualTo("2027-01-04T15:00:00Z");
    }

    @Test
    void advancesByADurationOrToALaterInstant() {
        assertThat(psp.advance("P1D").text("now")).isEqualTo("2027-01-05T15:00:00Z");
        assertThat(psp.advance("PT9H").text("now")).isEqualTo("2027-01-06T00:00:00Z");
        assertThat(psp.setClock(Instant.parse("2027-02-01T09:00:00Z")).text("now"))
                .isEqualTo("2027-02-01T09:00:00Z");
        assertThat(psp.clock().text("now")).isEqualTo("2027-02-01T09:00:00Z");
    }

    @Test
    void neverMovesBackwards() {
        psp.advance("P1D");

        assertRejected(psp.setClock(Instant.parse("2027-01-04T15:00:00Z")), "clock_cannot_move_backwards");
        assertInvalid(psp.advance("-PT1H"), "by_must_be_a_non_negative_duration");
        assertThat(psp.clock().text("now")).isEqualTo("2027-01-05T15:00:00Z");
    }

    @Test
    void anAdvanceDeliversEveryFactThatFellDueInTimeOrder() {
        String monday = attempt();
        String tuesday = attempt();
        psp.submit(monday, 1_000, "bank_ok");
        psp.advance("P1D");
        psp.submit(tuesday, 2_000, "bank_ok");

        psp.advance("P7D");

        assertThat(debitSucceeded(monday).path("occurredAt").asString()).isEqualTo("2027-01-06T15:00:00Z");
        assertThat(debitSucceeded(tuesday).path("occurredAt").asString()).isEqualTo("2027-01-07T15:00:00Z");
        assertThat(eventNumber(debitSucceeded(monday))).isLessThan(eventNumber(debitSucceeded(tuesday)));
        assertThat(psp.clock().text("now")).isEqualTo("2027-01-12T15:00:00Z");
    }

    @Test
    void resetEmptiesTheInstanceAndPutsTheClockBack() {
        String attempt = attempt();
        psp.authorize(attempt, 10_000, "card_ok");
        psp.advance("P2D");

        psp.reset();

        assertThat(psp.payment(attempt).status()).isEqualTo(404);
        assertThat(psp.facts(attempt)).isEmpty();
        assertThat(psp.clock().text("now")).isEqualTo("2027-01-04T15:00:00Z");
        // Its keys are forgotten too: the same call runs again.
        assertThat(psp.authorize(attempt, 20_000, "card_ok").number("payment", "amount")).isEqualTo(20_000);
    }

    private JsonNode debitSucceeded(String attempt) {
        return psp.facts(attempt).stream()
                .map(f -> f.path("fact"))
                .filter(f -> f.path("type").asString().equals("debit_succeeded"))
                .findFirst()
                .orElseThrow();
    }

    private static long eventNumber(JsonNode fact) {
        return Long.parseLong(fact.path("eventId").asString().substring("evt_".length()));
    }
}
