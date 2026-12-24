package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * Failover when one PSP is down (#137, design doc section 11, row 17): each PSP has a circuit
 * breaker fed by every call on it, and the router skips a PSP whose circuit is open. Every call on
 * an existing attempt stays with that attempt's PSP, whatever its circuit state.
 *
 * <p>Its application context is its own: PSP A's circuit opens after 2 calls in a row with no
 * answer that says what happened, and stays open a minute, longer than any test here, so only a
 * call's success closes it. The PSP timeout is 500 ms, and the lock 2 s so the sweeper takes up a
 * stuck payment soon. PSP A's chaos takes it down ("PSP A all timeouts").
 */
@DirtiesContext
@TestPropertySource(
        properties = {
            "plumb.orchestrator.psps.psp-a.circuit-breaker.failure-threshold=2",
            "plumb.orchestrator.psps.psp-a.circuit-breaker.open-for=1m",
            "plumb.orchestrator.psp-timeout=500ms",
            "plumb.orchestrator.idempotency.lock-duration=2s",
            "plumb.orchestrator.sweeper.interval=100ms"
        })
class PspFailoverTest extends OrchestratorTestBase {

    /**
     * Once A is back, the sweeper resolves the payments stuck there, and its successful queries
     * close A's circuit: no call on A is left to reach the next test.
     */
    @AfterEach
    void bringPspABack() {
        Simulators.PSP_A.admin().clearChaos();
        pspCalls.clearFaults();
        awaitSettled();
        await(() -> circuitState("psp-a"), s -> s == PspCircuits.CLOSED, "PSP A's circuit to close");
    }

    /**
     * PSP A goes down with a payment in <i>capture unknown</i> there. The sweeper's queries time
     * out, and A's circuit opens: new payments go to PSP B and succeed, while the stuck payment
     * stays pinned to A. Once A is back, the sweeper resolves it at A, its successful query closes
     * A's circuit, and new payments go to A again.
     */
    @Test
    void whilePspAIsDownNewPaymentsGoToPspBAndAPinnedPaymentWaitsForA() {
        Merchant merchant = newMerchant("new");
        assertThat(circuitState("psp-a")).isEqualTo(PspCircuits.CLOSED);
        // The capture's answer is lost once, on the orchestrator's side: the PSP never saw it.
        AtomicBoolean lost = new AtomicBoolean();
        pspCalls.fault(
                call -> call.operation().equals("capture") && call.amount() == 41_000 && !lost.getAndSet(true),
                call -> new PspResult.Unknown("simulated timeout"));
        Http.Response stuck = card(merchant, 41_000);
        String stuckId = stuck.string("id");
        String stuckAttempt = stuck.at("attempts").get(0).path("id").asString();
        awaitState(merchant, stuckId, "capture_unknown");
        Simulators.PSP_A.admin().chaos("{\"allTimeouts\":true}");

        await(() -> circuitState("psp-a"), s -> s == PspCircuits.OPEN, "PSP A's circuit to open");
        Http.Response failedOver = card(merchant, 42_000);

        assertThat(failedOver.status()).as(failedOver.text()).isEqualTo(201);
        assertThat(psp(failedOver, 0)).isEqualTo("psp-b");
        assertThat(awaitState(merchant, failedOver.string("id"), "captured").at("attempts")).hasSize(1);
        JsonNode pinned = getPayment(merchant, stuckId).at("attempts").get(0);
        assertThat(pinned.path("state").asString()).isEqualTo("capture_unknown");
        assertThat(pinned.path("psp").asString()).isEqualTo("psp-a");

        Simulators.PSP_A.admin().clearChaos();

        awaitState(merchant, stuckId, "captured");
        assertThat(Simulators.PSP_A.admin().factTypes(stuckAttempt)).containsExactly("authorized", "captured");
        assertThat(Simulators.PSP_B.admin().facts(stuckAttempt)).isEmpty();
        assertThat(pspCalls.calls(stuckAttempt))
                .filteredOn(c -> c.operation().equals("query"))
                .isNotEmpty();
        assertThat(circuitState("psp-a")).isEqualTo(PspCircuits.CLOSED);
        Http.Response backOnA = card(merchant, 43_000);
        assertThat(backOnA.status()).as(backOnA.text()).isEqualTo(201);
        assertThat(psp(backOnA, 0)).isEqualTo("psp-a");
    }

    /**
     * A soft-declined card's next attempt is routed afresh in its own T2: PSP A declined the first,
     * and A's circuit is open when the retry is due, so the second goes to PSP B.
     */
    @Test
    void aSoftDeclinedCardsNextAttemptIsRoutedAfreshToPspBWhileAIsDown() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        Http.Response declined =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(44_000, "card_soft_decline"));
        assertThat(declined.string("state")).isEqualTo("retry_scheduled");
        assertThat(psp(declined, 0)).isEqualTo("psp-a");

        // A is down on the orchestrator's side of the network: every call on it answers at once with
        // no answer that says what happened, so the clock advance's queries of payments other tests
        // left at A don't each wait out the PSP timeout.
        pspCalls.fault(call -> call.psp().equals("psp-a"), call -> new PspResult.Unknown("PSP A down"));
        for (int i = 0; i < 2; i++) {
            assertThat(card(merchant, 45_000).string("state")).isEqualTo("authorization_unknown");
        }
        assertThat(circuitState("psp-a")).isEqualTo(PspCircuits.OPEN);
        advanceClock("P1D");

        Http.Response retried =
                await(
                        () -> getPayment(merchant, declined.string("id")),
                        p -> p.at("attempts").size() == 2
                                && !p.at("attempts").get(1).path("state").asString().equals("created"),
                        "the second attempt to reach a PSP");
        assertThat(psp(retried, 1)).isEqualTo("psp-b");
        String secondAttempt = retried.at("attempts").get(1).path("id").asString();
        assertThat(pspCalls.calls(secondAttempt))
                .extracting(PspCallLog.Call::operation)
                .containsExactly("authorize");
    }

    private Http.Response card(Merchant merchant, long amount) {
        Http.Response created = createPayment(merchant, UUID.randomUUID().toString(), cardPayment(amount, "card_ok"));
        sent.add(() -> getPayment(merchant, created.string("id")));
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

    private static String psp(Http.Response payment, int attempt) {
        return payment.at("attempts").get(attempt).path("psp").asString();
    }

    /** The PSP's circuit state, as the actuator exports it. */
    private double circuitState(String psp) {
        Http.Response metric = http().get("/actuator/metrics/" + PspCircuits.METRIC + "?tag=psp:" + psp);
        assertThat(metric.status()).as(metric.text()).isEqualTo(200);
        return metric.at("measurements").path(0).path("value").asDouble();
    }
}
