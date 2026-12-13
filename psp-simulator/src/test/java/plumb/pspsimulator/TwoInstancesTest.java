package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import plumb.pspsimulator.WebhookReceiver.Delivery;

/** PSP A and PSP B as failover will see them: two instances, one receiver. */
class TwoInstancesTest {

    static WebhookReceiver receiver;
    static SimulatorInstance pspA;
    static SimulatorInstance pspB;

    @BeforeAll
    static void start() {
        receiver = WebhookReceiver.start();
        pspA = SimulatorInstance.start("psp-a", receiver.url());
        pspB = SimulatorInstance.start("psp-b", receiver.url());
    }

    @AfterAll
    static void stop() {
        pspA.close();
        pspB.close();
        receiver.close();
    }

    @Test
    void eachInstanceNamesItselfAndKeepsItsOwnStateAndEventIds() {
        String onA = SimulatorInstance.id("att");
        String onB = SimulatorInstance.id("att");

        assertThat(pspA.authorize(onA, 1_000, "card_ok").text("psp")).isEqualTo("psp-a");
        assertThat(pspB.authorize(onB, 1_000, "card_ok").text("psp")).isEqualTo("psp-b");

        assertThat(pspB.payment(onA).status()).isEqualTo(404);
        assertThat(pspB.payment(onA).text("psp")).isEqualTo("psp-b");

        Delivery fromA = receiver.awaitAcknowledged(onA, 1).get(0);
        Delivery fromB = receiver.awaitAcknowledged(onB, 1).get(0);
        assertThat(fromA.fact().path("psp").asString()).isEqualTo("psp-a");
        assertThat(fromB.fact().path("psp").asString()).isEqualTo("psp-b");
        // Two fresh instances number their facts independently, so only (psp, event id) is unique.
        assertThat(fromA.eventId()).isEqualTo(fromB.eventId());
    }
}
