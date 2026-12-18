package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * A clock push a simulator misses is retried until the simulator acknowledges it (ADR 0015). The
 * orchestrator reaches PSP B through a {@link ClockPushProxy}, which refuses the pushes a test
 * asks it to, as if PSP B were down for them. Pushes are retried every 20 ms, and a step
 * waits 500 ms for an acknowledgement before it goes on without it.
 *
 * <p>Its application context is its own, and is closed after it.
 */
@DirtiesContext
@TestPropertySource(
        properties = {
            "plumb.orchestrator.clock.push-retry=20ms",
            "plumb.orchestrator.clock.push-patience=500ms"
        })
class ClockPushRetryTest extends OrchestratorTestBase {

    private static final ClockPushProxy PSP_B = Simulators.PSP_B_PROXY;

    @Test
    void aPushTheSimulatorMissesIsRetriedUntilAcknowledgedBeforeTheAdvanceAnswers() {
        PSP_B.refuseNextPushes(3);
        int pushesBefore = PSP_B.pushes();

        Http.Response advanced = advanceClock("PT2H");

        assertThat(advanced.status()).as(advanced.text()).isEqualTo(200);
        Instant now = Instant.parse(advanced.string("now"));
        assertThat(Simulators.PSP_B.admin().clock()).isEqualTo(now);
        assertThat(PSP_B.pushes() - pushesBefore).isGreaterThanOrEqualTo(4);
    }

    /**
     * A simulator down for longer than a step waits doesn't stop time: the advance goes on without
     * it, and the push goes on being retried until the simulator acknowledges it.
     */
    @Test
    void aPushStillMissedWhenTheStepGoesOnIsRetriedUntilAcknowledged() {
        PSP_B.refuseNextPushes(50);

        Http.Response advanced = advanceClock("PT2H");

        assertThat(advanced.status()).as(advanced.text()).isEqualTo(200);
        Instant now = Instant.parse(advanced.string("now"));
        assertThat(Simulators.PSP_A.admin().clock()).isEqualTo(now);
        await(() -> Simulators.PSP_B.admin().clock(), now::equals, "PSP B at " + now);
    }
}
