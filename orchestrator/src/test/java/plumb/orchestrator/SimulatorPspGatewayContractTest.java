package plumb.orchestrator;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import plumb.pspsimulator.PspSimulatorApplication;

/**
 * The {@link PspGateway} contract suite against {@link SimulatorPspGateway}, run whole against
 * each simulator instance the orchestrator routes to, PSP A and PSP B, so PSP B is proven to
 * behave as PSP A does before the router sends payments to it (#139). Each instance runs under its
 * own name, webhook secret and URL, and the test report names it: a failure reads
 * "PSP B (psp-b) > ...".
 *
 * <p>Each instance is one of its own, not the shared {@link Simulators}: started in the test JVM
 * with its own clock and no webhook receiver, and reset before each test, so the clock starts each
 * test on a Monday at 15:00. Scenarios come from the simulator's test tokens
 * (psp-simulator/README.md).
 */
class SimulatorPspGatewayContractTest {

    @Nested
    @DisplayName("PSP A (psp-a)")
    class PspA extends AgainstSimulator {
        PspA() {
            super("psp-a");
        }
    }

    @Nested
    @DisplayName("PSP B (psp-b)")
    class PspB extends AgainstSimulator {
        PspB() {
            super("psp-b");
        }
    }

    /** The contract suite against one simulator instance, started for its class and stopped after. */
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    abstract static class AgainstSimulator extends PspGatewayContract {

        /** Shorter than the simulator's hang, so the timeout and in-flight scenarios time out. */
        private static final Duration PSP_TIMEOUT = Duration.ofSeconds(1);

        private final String name;
        private ConfigurableApplicationContext simulator;
        private SimulatorAdmin admin;
        private SimulatorPspGateway gateway;

        AgainstSimulator(String name) {
            this.name = name;
        }

        @BeforeAll
        void startSimulator() {
            simulator =
                    PspSimulatorApplication.application()
                            .run(
                                    List.of(
                                                    "--server.port=0",
                                                    "--spring.main.banner-mode=off",
                                                    // The orchestrator's database is on this
                                                    // classpath; a simulator keeps everything in
                                                    // memory.
                                                    "--spring.autoconfigure.exclude="
                                                            + DataSourceAutoConfiguration.class.getName()
                                                            + ","
                                                            + FlywayAutoConfiguration.class.getName(),
                                                    "--simulator.name=" + name,
                                                    "--simulator.webhook.url=",
                                                    "--simulator.webhook.secret=" + secret(),
                                                    "--simulator.hang=3s",
                                                    "--simulator.retry-after=1s")
                                            .toArray(String[]::new));
            URI url = URI.create("http://localhost:" + simulator.getEnvironment().getProperty("local.server.port"));
            admin = new SimulatorAdmin(url);
            gateway = new SimulatorPspGateway(properties(url));
        }

        /**
         * The instance's webhook signing secret, as {@link Simulators#secret} names it (not called,
         * so as not to start the shared instances).
         */
        private String secret() {
            return "whsec_test_only_" + name;
        }

        @AfterAll
        void stopSimulator() {
            simulator.close();
        }

        @BeforeEach
        void resetSimulator() {
            admin.reset();
        }

        /** Just enough settings for the adapter: the one PSP, and its timeout. */
        private OrchestratorProperties properties(URI url) {
            return new OrchestratorProperties(
                    Instant.parse("2027-01-04T15:00:00Z"),
                    null,
                    Map.of(name, new OrchestratorProperties.Psp(url, Duration.ofDays(7), secret(), EnumSet.allOf(Method.class), null)),
                    Map.of(Method.CARD, List.of(name), Method.ACH, List.of(name)),
                    PSP_TIMEOUT,
                    new OrchestratorProperties.CaptureWorker(Duration.ofSeconds(1)),
                    // None of the rest is the adapter's: inbox worker, sweeper, T3, webhook
                    // tolerance, idempotency, risk, fees, retries.
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        private final PspUnderTest underTest =
                new PspUnderTest() {

                    @Override
                    public PspGateway gateway() {
                        return gateway;
                    }

                    @Override
                    public String name() {
                        return name;
                    }

                    @Override
                    public String card() {
                        return "card_ok";
                    }

                    @Override
                    public String cardSoftDecline() {
                        return "card_soft_decline";
                    }

                    @Override
                    public String cardHardDecline() {
                        return "card_hard_decline";
                    }

                    @Override
                    public Optional<String> cardAnswerLostOn(Operation operation) {
                        return Optional.of("card_timeout_after_" + operation.wireName());
                    }

                    @Override
                    public Optional<String> cardFailsUnrunOn(Operation operation) {
                        return Optional.of("card_5xx_without_effect_on_" + operation.wireName());
                    }

                    @Override
                    public Optional<String> cardNotExecutedOn(Operation operation) {
                        return Optional.of("card_rate_limited_on_" + operation.wireName());
                    }

                    @Override
                    public Optional<String> cardInFlightOn(Operation operation) {
                        return Optional.of("card_in_flight_on_" + operation.wireName());
                    }

                    @Override
                    public String bankAccount() {
                        return "bank_ok";
                    }

                    @Override
                    public Optional<String> bankAnswerLostOn(Operation operation) {
                        return Optional.of("bank_5xx_with_effect_on_" + operation.wireName());
                    }

                    @Override
                    public Optional<String> bankNotExecutedOn(Operation operation) {
                        return Optional.of("bank_rate_limited_on_" + operation.wireName());
                    }

                    @Override
                    public boolean payerPassesStepUp(String attemptId) {
                        Http.Response response = admin.stepUp(attemptId, "passed");
                        if (response.status() != 200) {
                            throw new IllegalStateException("step-up refused: " + response.status() + " " + response.text());
                        }
                        return true;
                    }

                    @Override
                    public boolean debitSucceeds(String attemptId) {
                        // Submitted Monday 15:00: it succeeds two business days later, Wednesday 15:00.
                        admin.advance("P2D");
                        return true;
                    }

                    @Override
                    public boolean cancelWindowCloses(String attemptId) {
                        // Cancel works until the end of the submit business day, Monday.
                        admin.advance("P1D");
                        return true;
                    }

                    @Override
                    public boolean achCancelWindowOpensOnSubmit() {
                        return true;
                    }
                };

        @Override
        PspUnderTest psp() {
            return underTest;
        }
    }
}
