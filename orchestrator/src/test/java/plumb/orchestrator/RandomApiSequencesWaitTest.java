package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Which looks at a payment {@link RandomApiSequencesTest} waits on before it moves the clock
 * again: only those a PSP call can still change. Anything only the clock moves must not be waited
 * on, or each wait lasts its whole 15 s (#160).
 */
class RandomApiSequencesWaitTest {

    @Test
    void aPspCallInFlightOrOfUnknownOutcomeIsOutstanding() {
        for (String state : new String[] {"authorizing", "capturing", "voiding", "submitting", "canceling"}) {
            assertThat(outstanding(state + " attempt:" + state)).as(state).isTrue();
        }
        assertThat(outstanding("submit_unknown attempt:submit_unknown")).isTrue();
        // A refund the PSP has not answered: the sweeper resends it.
        assertThat(outstanding("succeeded attempt:succeeded refund:requested")).isTrue();
        assertThat(outstanding("succeeded attempt:succeeded refund:refund_unknown")).isTrue();
    }

    @Test
    void whatOnlyTheClockMovesIsNotOutstanding() {
        assertThat(outstanding("processing attempt:processing")).isFalse();
        assertThat(outstanding("awaiting_step_up attempt:awaiting_step_up")).isFalse();
        // An ACH refund the PSP accepted stays requested until its processing days pass.
        assertThat(outstanding("succeeded attempt:succeeded refund:accepted")).isFalse();
    }

    private static boolean outstanding(String look) {
        return RandomApiSequencesTest.pspCallOutstanding(look);
    }
}
