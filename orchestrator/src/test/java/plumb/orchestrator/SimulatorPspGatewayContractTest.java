package plumb.orchestrator;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import plumb.pspsimulator.PspSimulatorApplication;

/**
 * The {@link PspGateway} contract suite against {@link SimulatorPspGateway}, over a PSP simulator
 * instance of its own: started in the test JVM with its own clock and no webhook receiver, and
 * reset before each test, so the clock starts each test on a Monday at 15:00. Scenarios come from
 * the simulator's test tokens (psp-simulator/README.md).
 */
class SimulatorPspGatewayContractTest extends PspGatewayContract {

    private static final String NAME = "psp-contract";
    /** Shorter than the simulator's hang, so the timeout and in-flight scenarios time out. */
    private static final Duration PSP_TIMEOUT = Duration.ofSeconds(1);

    private static ConfigurableApplicationContext simulator;
    private static SimulatorAdmin admin;
    private static SimulatorPspGateway gateway;

    @BeforeAll
    static void startSimulator() {
        simulator =
                PspSimulatorApplication.application()
                        .run(
                                List.of(
                                                "--server.port=0",
                                                "--spring.main.banner-mode=off",
                                                // The orchestrator's database is on this classpath;
                                                // a simulator keeps everything in memory.
                                                "--spring.autoconfigure.exclude="
                                                        + DataSourceAutoConfiguration.class.getName()
                                                        + ","
                                                        + FlywayAutoConfiguration.class.getName(),
                                                "--simulator.name=" + NAME,
                                                "--simulator.webhook.url=",
                                                "--simulator.hang=3s",
                                                "--simulator.retry-after=1s")
                                        .toArray(String[]::new));
        URI url = URI.create("http://localhost:" + simulator.getEnvironment().getProperty("local.server.port"));
        admin = new SimulatorAdmin(url);
        gateway = new SimulatorPspGateway(properties(url));
    }

    @AfterAll
    static void stopSimulator() {
        simulator.close();
    }

    @BeforeEach
    void resetSimulator() {
        admin.reset();
    }

    /** Just enough settings for the adapter: the one PSP, and its timeout. */
    private static OrchestratorProperties properties(URI url) {
        return new OrchestratorProperties(
                Instant.parse("2027-01-04T15:00:00Z"),
                null,
                Map.of(NAME, new OrchestratorProperties.Psp(url, Duration.ofDays(7), "whsec_test_only")),
                Map.of(Method.CARD, NAME, Method.ACH, NAME),
                PSP_TIMEOUT,
                new OrchestratorProperties.CaptureWorker(Duration.ofSeconds(1)),
                // None of the rest is the adapter's: inbox worker, sweeper, T3, webhook tolerance,
                // idempotency, risk, fees, retries.
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    private static final PspUnderTest SIMULATOR =
            new PspUnderTest() {

                @Override
                public PspGateway gateway() {
                    return gateway;
                }

                @Override
                public String name() {
                    return NAME;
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
        return SIMULATOR;
    }
}
