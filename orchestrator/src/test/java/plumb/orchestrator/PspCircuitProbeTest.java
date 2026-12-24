package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * A PSP's circuit closes again through half-open probes (#137, design doc section 11, row 17):
 * once it has been open a while, the router sends one new attempt to the PSP as a probe, and the
 * probe's answer closes the circuit or opens it again. A probe whose call is never sent doesn't
 * hold the circuit half-open.
 *
 * <p>Its application context is its own: PSP A's circuit opens after 2 calls in a row with no
 * answer that says what happened, and probes after 2 s, which every step that must come before
 * the next probe has to fit in. The PSP timeout is 500 ms. The lock keeps
 * its 30 s, so the sweeper takes up no payment stuck at A during a test, and only the router's
 * probes move A's circuit.
 */
@DirtiesContext
@TestPropertySource(
        properties = {
            "plumb.orchestrator.psps.psp-a.circuit-breaker.failure-threshold=2",
            "plumb.orchestrator.psps.psp-a.circuit-breaker.open-for=2s",
            "plumb.orchestrator.psp-timeout=500ms"
        })
class PspCircuitProbeTest extends OrchestratorTestBase {

    /**
     * Payments that succeeded have their capture sent before the next test takes A down; those
     * stuck at A wait for the sweeper, past the class.
     */
    @AfterEach
    void bringPspABack() {
        Simulators.PSP_A.admin().clearChaos();
        awaitSettled();
    }

    @Test
    void oncePspARecoversAHalfOpenProbeClosesItsCircuitAndNewPaymentsGoToAAgain() throws Exception {
        Merchant merchant = newMerchant("new");
        openPspAsCircuit(merchant);
        assertThat(psp(card(merchant, 52_000))).as("open: to B").isEqualTo("psp-b");

        Simulators.PSP_A.admin().clearChaos();
        Thread.sleep(2_100);
        Http.Response probe = card(merchant, 53_000);
        Http.Response after = card(merchant, 54_000);

        assertThat(probe.status()).as(probe.text()).isEqualTo(201);
        assertThat(psp(probe)).isEqualTo("psp-a");
        assertThat(after.status()).as(after.text()).isEqualTo(201);
        assertThat(psp(after)).isEqualTo("psp-a");
    }

    /**
     * The orchestrator crashes after T2 routed the probe to PSP A and before its authorize was sent,
     * so the probe never reports. Meanwhile new payments still go to B, as a probe is out; once it
     * has been out 2 s, a further probe goes to A, and closes its circuit.
     */
    @Test
    void aProbeWhoseCallIsNeverSentDoesNotHoldTheCircuitHalfOpen() throws Exception {
        Merchant merchant = newMerchant("new");
        openPspAsCircuit(merchant);
        Simulators.PSP_A.admin().clearChaos();
        Thread.sleep(2_100);
        pspCalls.crashBefore(call -> call.operation().equals("authorize") && call.amount() == 55_000);

        Http.Response lost = card(merchant, 55_000);
        Http.Response whileOut = card(merchant, 56_000);

        assertThat(lost.status()).as(lost.text()).isEqualTo(500);
        assertThat(psp(whileOut)).as("a probe is out: to B").isEqualTo("psp-b");

        Thread.sleep(2_100);
        Http.Response probe = card(merchant, 57_000);
        Http.Response after = card(merchant, 58_000);

        assertThat(probe.status()).as(probe.text()).isEqualTo(201);
        assertThat(psp(probe)).isEqualTo("psp-a");
        assertThat(psp(after)).isEqualTo("psp-a");
    }

    /** Takes PSP A down and sends it 2 payments, which time out: its circuit opens. */
    private void openPspAsCircuit(Merchant merchant) {
        Simulators.PSP_A.admin().chaos("{\"allTimeouts\":true}");
        for (long amount : new long[] {50_000, 51_000}) {
            Http.Response timedOut = card(merchant, amount);
            assertThat(timedOut.string("state")).isEqualTo("authorization_unknown");
            assertThat(psp(timedOut)).isEqualTo("psp-a");
        }
    }

    private Http.Response card(Merchant merchant, long amount) {
        Http.Response created = createPayment(merchant, UUID.randomUUID().toString(), cardPayment(amount, "card_ok"));
        if (created.status() == 201) sent.add(() -> getPayment(merchant, created.string("id")));
        return created;
    }

    /** A payment's states while a PSP call on it is still to come: its capture, or the sweeper's. */
    private static final Set<String> UNSETTLED =
            Set.of("authorizing", "authorization_unknown", "authorized", "capturing", "capture_unknown");

    /** Payments the test sent that may still call PSP A after it, as a capture or a sweep would. */
    private final List<Supplier<Http.Response>> sent = new ArrayList<>();

    /** Waits until no payment the test sent has a PSP call to come, so none reaches the next test. */
    private void awaitSettled() {
        for (Supplier<Http.Response> payment : sent) {
            await(payment, p -> !UNSETTLED.contains(p.string("state")), "a payment to settle");
        }
        sent.clear();
    }

    private static String psp(Http.Response payment) {
        return payment.at("attempts").get(0).path("psp").asString();
    }
}
