package plumb.pspsimulator;

import org.junit.jupiter.api.BeforeEach;

/** A test against the shared PSP A instance, reset before each test. */
abstract class SharedSimulatorTest {

    final SimulatorInstance psp = SimulatorInstance.shared();
    final WebhookReceiver receiver = SimulatorInstance.sharedReceiver();

    @BeforeEach
    void isolate() {
        psp.reset();
        receiver.acknowledgeAll();
    }

    static String attempt() {
        return SimulatorInstance.id("att");
    }

    static String refundId() {
        return SimulatorInstance.id("rfd");
    }
}
