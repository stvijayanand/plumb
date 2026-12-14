package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;
import static plumb.pspsimulator.CardPaymentsTest.assertRejected;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import plumb.pspsimulator.SimulatorInstance.Response;
import tools.jackson.databind.JsonNode;

/** ADR 0015: an instance whose clock is owned by another process, played here by the test. */
class ClockOwnerTest {

    private static final Instant OWNER_TIME = Instant.parse("2027-02-01T10:00:00Z"); // a Monday

    private HttpServer owner;
    private volatile int ownerStatus = 200;
    private volatile Instant ownerTime = OWNER_TIME;
    private SimulatorInstance psp;

    @BeforeEach
    void startOwner() throws IOException {
        owner = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        owner.createContext("/admin/clock", exchange -> {
            byte[] body = "{\"now\":\"%s\"}".formatted(ownerTime).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(ownerStatus, ownerStatus == 200 ? body.length : -1);
            if (ownerStatus == 200) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        owner.start();
    }

    @AfterEach
    void stop() {
        if (psp != null) {
            psp.close();
        }
        owner.stop(0);
    }

    private SimulatorInstance startOwned() {
        return SimulatorInstance.start(
                "psp-owned",
                null,
                "--simulator.clock-owner-url=http://localhost:%d/admin/clock".formatted(owner.getAddress().getPort()),
                "--simulator.clock-owner-retry=50ms");
    }

    @Test
    void takesTheOwnersTimeAtStartup() {
        psp = startOwned();

        awaitClock(OWNER_TIME);
    }

    @Test
    void keepsAskingUntilTheOwnerAnswers() {
        ownerStatus = 503;
        psp = startOwned();
        assertThat(psp.clock().text("now")).isEqualTo(SimulatorInstance.CLOCK_START.toString());

        ownerStatus = 200;

        awaitClock(OWNER_TIME);
    }

    @Test
    void refusesDirectAdvances() {
        psp = startOwned();
        awaitClock(OWNER_TIME);

        assertRejected(psp.advance("P1D"), "clock_owned");
        assertRejected(psp.setClock(OWNER_TIME.plusSeconds(60)), "clock_owned");
        assertThat(psp.clock().text("now")).isEqualTo(OWNER_TIME.toString());
    }

    @Test
    void aPushMovesTheClockAndListsTheFactsItEmitted() {
        psp = startOwned();
        awaitClock(OWNER_TIME);
        String attempt = SimulatorInstance.id("att");
        psp.submit(attempt, 1_000, "bank_ok");

        Response r = psp.push(OWNER_TIME.plus(java.time.Duration.ofDays(2)));

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.text("now")).isEqualTo("2027-02-03T10:00:00Z");
        List<JsonNode> facts = psp.facts(attempt);
        assertThat(facts).hasSize(2);
        JsonNode succeeded = facts.get(1).path("fact");
        assertThat(succeeded.path("type").asString()).isEqualTo("debit_succeeded");
        assertThat(r.at("emittedEventIds")).hasSize(1);
        assertThat(r.at("emittedEventIds").get(0).asString()).isEqualTo(succeeded.path("eventId").asString());
    }

    @Test
    void aPushForATimeAlreadyPassedChangesNothing() {
        psp = startOwned();
        awaitClock(OWNER_TIME);

        Response r = psp.push(OWNER_TIME.minusSeconds(3600));

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.text("now")).isEqualTo(OWNER_TIME.toString());
        assertThat(r.at("emittedEventIds")).isEmpty();
    }

    @Test
    void aResetTakesTheOwnersTimeAgain() {
        psp = startOwned();
        awaitClock(OWNER_TIME);
        ownerTime = OWNER_TIME.plusSeconds(3600);

        psp.reset();

        awaitClock(ownerTime);
    }

    private void awaitClock(Instant expected) {
        WebhookReceiver.await(
                () -> psp.clock().text("now").equals(expected.toString()), "the clock to reach " + expected);
    }
}
