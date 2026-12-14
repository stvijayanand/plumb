package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;
import static plumb.pspsimulator.CardPaymentsTest.assertInvalid;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import plumb.pspsimulator.SimulatorInstance.Response;
import plumb.pspsimulator.WebhookReceiver.Delivery;

/** The seeded chaos profile: faults at random, replayed exactly by the same seed. */
class ChaosTest extends SharedSimulatorTest {

    private static final String ERRORS =
            "{\"seed\":42,\"errorWithEffectRate\":0.3,\"errorWithoutEffectRate\":0.3}";

    @Test
    void theSameSeedReplaysTheSameFaults() {
        assertThat(psp.setChaos(ERRORS).status()).isEqualTo(200);
        List<Integer> first = authorizeTwelve();
        psp.reset();
        psp.setChaos(ERRORS);
        List<Integer> second = authorizeTwelve();

        assertThat(second).isEqualTo(first);
        assertThat(first).contains(200, 500);
    }

    @Test
    void aChaosFaultFiresOnTheFirstCallOnlyAndTheResendGetsTheTrueOutcome() {
        psp.setChaos("{\"seed\":1,\"errorWithEffectRate\":1}");
        String attempt = attempt();

        assertThat(psp.authorize(attempt, 1_000, "card_ok").status()).isEqualTo(500);
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("authorized");
        assertThat(psp.authorize(attempt, 1_000, "card_ok").status()).isEqualTo(200);
    }

    @Test
    void aTimeoutAfterSuccessAppliesTheCallAndTimesOut() {
        psp.setChaos("{\"seed\":1,\"timeoutAfterSuccessRate\":1}");
        String attempt = attempt();

        assertThat(psp.authorize(attempt, 1_000, "card_ok").timedOut()).isTrue();
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("authorized");
    }

    @Test
    void latencySlowsACall() {
        psp.setChaos("{\"seed\":1,\"latencyRate\":1,\"latency\":\"PT0.3S\"}");

        long start = System.nanoTime();
        Response r = psp.authorize(attempt(), 1_000, "card_ok");

        assertThat(r.status()).isEqualTo(200);
        assertThat((System.nanoTime() - start) / 1_000_000).isGreaterThanOrEqualTo(300);
    }

    @Test
    void allTimeoutsTakesThePspDownQueriesIncluded() {
        String attempt = attempt();
        psp.authorize(attempt, 1_000, "card_ok");

        psp.setChaos("{\"allTimeouts\":true}");

        assertThat(psp.capture(attempt, 1_000).timedOut()).isTrue();
        assertThat(psp.payment(attempt).timedOut()).isTrue();
        psp.clearChaos();
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("authorized");
    }

    @Test
    void droppedWebhooksAreRecordedAndNeverSent() {
        psp.setChaos("{\"seed\":1,\"dropWebhookRate\":1}");
        String attempt = attempt();
        psp.authorize(attempt, 1_000, "card_ok");

        assertThat(psp.facts(attempt).get(0).path("delivery").asString()).isEqualTo("dropped");
    }

    @Test
    void duplicatedWebhooksArriveTwiceWithOneEventId() {
        psp.setChaos("{\"seed\":1,\"duplicateWebhookRate\":1}");
        String attempt = attempt();
        psp.authorize(attempt, 1_000, "card_ok");

        List<Delivery> deliveries = receiver.awaitAcknowledged(attempt, 2);
        assertThat(deliveries.get(0).eventId()).isEqualTo(deliveries.get(1).eventId());
    }

    @Test
    void outOfOrderWebhooksArriveNewestFirst() {
        psp.setChaos("{\"seed\":1,\"outOfOrderWebhookRate\":1}");
        String attempt = attempt();
        psp.authorize(attempt, 1_000, "card_ok");
        psp.capture(attempt, 1_000);

        assertThat(receiver.awaitAcknowledged(attempt, 2))
                .extracting(Delivery::type)
                .containsExactly("captured", "authorized");
    }

    @Test
    void aScenarioTokenTakesPriorityOverChaos() {
        psp.setChaos("{\"seed\":1,\"errorWithoutEffectRate\":1}");

        Response r = psp.authorize(attempt(), 1_000, "card_rate_limited_on_authorize");

        assertThat(r.status()).isEqualTo(429);
    }

    @Test
    void clearingOrResettingTurnsChaosOff() {
        psp.setChaos(ERRORS);
        assertThat(psp.get("/admin/chaos").at("chaos", "seed").asLong()).isEqualTo(42);

        psp.clearChaos();
        assertThat(psp.get("/admin/chaos").at("chaos").isMissingNode()
                        || psp.get("/admin/chaos").at("chaos").isNull())
                .isTrue();
        assertThat(authorizeTwelve()).containsOnly(200);

        psp.setChaos(ERRORS);
        psp.reset();
        assertThat(authorizeTwelve()).containsOnly(200);
    }

    @Test
    void rejectsAnInvalidProfile() {
        assertInvalid(psp.setChaos("{\"errorWithEffectRate\":1.5}"), "rate_out_of_range");
        assertInvalid(
                psp.setChaos("{\"errorWithEffectRate\":0.6,\"errorWithoutEffectRate\":0.6}"),
                "call_fault_rates_exceed_1");
    }

    private List<Integer> authorizeTwelve() {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            statuses.add(psp.authorize(attempt(), 1_000, "card_ok").status());
        }
        return statuses;
    }
}
