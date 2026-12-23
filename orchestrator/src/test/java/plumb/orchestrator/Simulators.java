package plumb.orchestrator;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import plumb.pspsimulator.PspSimulatorApplication;

/**
 * PSP A and PSP B, two PSP simulator instances started in the test JVM on random ports, once per
 * JVM and shared by every test class. Tests reach them only over HTTP: as the orchestrator does,
 * and through their admin API. They deliver their webhooks to the orchestrator under test over
 * real HTTP, and take its simulated time when they start, as their clock owner (ADR 0015), both
 * through {@link OrchestratorRelay}. Their clock then moves only when the orchestrator pushes.
 */
final class Simulators {

    /** Where both instances' clocks start: the orchestrator's simulated clock in tests. */
    static final Instant CLOCK_START = Instant.parse("2027-01-04T15:00:00Z"); // a Monday

    static final Simulator PSP_A = start("psp-a");
    static final Simulator PSP_B = start("psp-b");

    /**
     * The orchestrator reaches PSP B through this proxy, which forwards everything unless a test
     * asks it to refuse clock pushes. PSP A is every method's primary, so PSP B sees only pushes,
     * except in {@link PspRoutingTest}, where PSP A takes card only and ACH goes to PSP B, and in
     * the failover tests ({@link PspFailoverTest}, {@link PspCircuitProbeTest}), where PSP A's
     * circuit opens.
     */
    static final ClockPushProxy PSP_B_PROXY = new ClockPushProxy(PSP_B.url());

    private Simulators() {}

    /** The instance's webhook signing secret, which the orchestrator is configured with too. */
    static String secret(String name) {
        return "whsec_test_only_" + name;
    }

    /** One running instance. */
    record Simulator(String name, URI url, SimulatorAdmin admin, ConfigurableApplicationContext context)
            implements AutoCloseable {

        /** Stops the instance, as if it went down. */
        @Override
        public void close() {
            context.close();
        }
    }

    /**
     * Starts one more instance, owned by the orchestrator's clock like PSP A and PSP B but unknown
     * to the orchestrator, which never calls it or pushes to it: it has only its startup pull. The
     * caller stops it.
     */
    static Simulator startAnother(String name) {
        return start(name);
    }

    private static Simulator start(String name) {
        ConfigurableApplicationContext context =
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
                                                "--simulator.name=" + name,
                                                "--simulator.clock-start=" + CLOCK_START,
                                                "--simulator.clock-owner-url="
                                                        + OrchestratorRelay.INSTANCE.clockUrl(),
                                                "--simulator.clock-owner-retry=100ms",
                                                // Delivered to the orchestrator under test,
                                                // through the relay, and retried quickly while
                                                // none is running.
                                                "--simulator.webhook.url="
                                                        + OrchestratorRelay.INSTANCE.webhookUrl(name),
                                                "--simulator.webhook.secret=" + secret(name),
                                                "--simulator.webhook.max-deliveries=100",
                                                "--simulator.webhook.initial-backoff=100ms",
                                                "--simulator.webhook.max-backoff=1s")
                                        .toArray(String[]::new));
        URI url =
                URI.create(
                        "http://localhost:"
                                + context.getEnvironment().getProperty("local.server.port"));
        return new Simulator(name, url, new SimulatorAdmin(url), context);
    }
}
