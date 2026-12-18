package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * The simulated clock (ADR 0015, #97): the orchestrator owns it, it stands still until advanced
 * or set through the admin API, and it never moves backwards. Every test class shares the clock
 * (one database), so these tests read where it stands first and move it on from there.
 */
class ClockTest extends OrchestratorTestBase {

    @Test
    void advancingMovesTheClockOnByTheDurationAndItStandsStillAfter() {
        Instant before = clockNow();

        Http.Response advanced = advanceClock("PT90M");

        assertThat(advanced.status()).as(advanced.text()).isEqualTo(200);
        assertThat(Instant.parse(advanced.string("now"))).isEqualTo(before.plus(Duration.ofMinutes(90)));
        assertThat(clockNow()).isEqualTo(before.plus(Duration.ofMinutes(90)));
    }

    @Test
    void advancingMovesBothSimulators() {
        Instant now = Instant.parse(advanceClock("P1DT2H").string("now"));

        assertThat(Simulators.PSP_A.admin().clock()).isEqualTo(now);
        assertThat(Simulators.PSP_B.admin().clock()).isEqualTo(now);
    }

    @Test
    void settingTheClockMovesBothSimulators() {
        Instant to = clockNow().plus(Duration.ofHours(7));

        setClock(to);

        assertThat(Simulators.PSP_A.admin().clock()).isEqualTo(to);
        assertThat(Simulators.PSP_B.admin().clock()).isEqualTo(to);
    }

    /** A simulator that was down when the clock moved takes the orchestrator's time when it starts. */
    @Test
    void aSimulatorStartedAfterAnAdvanceCatchesUpFromTheOrchestrator() {
        Instant now = Instant.parse(advanceClock("PT5H").string("now"));

        try (Simulators.Simulator restarted = Simulators.startAnother("psp-restarted")) {
            await(() -> restarted.admin().clock(), now::equals, "the restarted simulator at " + now);
        }
    }

    @Test
    void aNegativeAdvanceIsRejectedAndTheClockStaysPut() {
        Instant before = clockNow();

        Http.Response advanced = advanceClock("-PT1H");

        assertThat(advanced.status()).isEqualTo(400);
        assertThat(advanced.string("reason")).isEqualTo("by_must_be_a_non_negative_duration");
        assertThat(clockNow()).isEqualTo(before);
    }

    @Test
    void settingTheClockIsSafeToRetry() {
        Instant to = clockNow().plus(Duration.ofHours(3));

        Http.Response first = setClock(to);
        Http.Response retried = setClock(to);

        assertThat(first.status()).as(first.text()).isEqualTo(200);
        assertThat(retried.status()).as(retried.text()).isEqualTo(200);
        assertThat(Instant.parse(retried.string("now"))).isEqualTo(to);
        assertThat(clockNow()).isEqualTo(to);
    }

    @Test
    void settingTheClockBackwardsIsRejectedAndTheClockStaysPut() {
        Instant before = clockNow();

        Http.Response set = setClock(before.minusSeconds(1));

        assertThat(set.status()).isEqualTo(409);
        assertThat(set.string("error")).isEqualTo("clock_cannot_move_backwards");
        assertThat(clockNow()).isEqualTo(before);
    }
}
