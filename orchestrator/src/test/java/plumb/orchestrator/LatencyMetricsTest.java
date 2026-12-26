package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The latency numbers of design doc section 10, read from the actuator after real payments (#152):
 * create-payment latency without the time spent in {@code PspGateway} calls, as a timer with
 * percentiles, and the risk client's latency. Every reading is a difference, because the context
 * and its meters are shared by other test classes.
 */
class LatencyMetricsTest extends OrchestratorTestBase {

    static final String CREATE = "payments.create.duration";
    static final String RISK_CLIENT = "risk.client.duration";
    static final Duration SLOW_PSP = Duration.ofSeconds(1);

    /** A timer's count and total time in seconds, as the actuator reports them. */
    record Timer(long count, double totalSeconds) {

        double meanSeconds() {
            return totalSeconds / count;
        }

        Timer since(Timer before) {
            return new Timer(count - before.count, totalSeconds - before.totalSeconds);
        }
    }

    @Test
    void createPaymentLatencyLeavesOutTheTimeAPspCallTakes() {
        Merchant merchant = newMerchant("new");
        pspCalls.afterCall(call -> call.operation().equals("authorize"), call -> sleep(SLOW_PSP));
        Timer before = timer(CREATE);

        long started = System.nanoTime();
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(20_000, "card_ok"));
        Duration whole = Duration.ofNanos(System.nanoTime() - started);

        assertThat(created.status()).as(created.text()).isEqualTo(201);
        assertThat(whole).as("the request waited on the slow PSP").isGreaterThanOrEqualTo(SLOW_PSP);
        Timer recorded = timer(CREATE).since(before);
        assertThat(recorded.count()).isEqualTo(1);
        assertThat(recorded.totalSeconds())
                .as("what the timer holds is the request without the PSP's second")
                .isPositive()
                .isLessThan(whole.minus(SLOW_PSP).plusMillis(100).toNanos() / 1e9);
    }

    @Test
    void createPaymentLatencyHasPercentiles() {
        Merchant merchant = newMerchant("new");
        createPayment(merchant, UUID.randomUUID().toString(), cardPayment(20_000, "card_ok"));

        for (String phi : new String[] {"0.5", "0.95", "0.99"}) {
            Http.Response percentile =
                    http().get("/actuator/metrics/" + CREATE + ".percentile?tag=phi:" + phi);
            assertThat(percentile.status()).as(phi + ": " + percentile.text()).isEqualTo(200);
            assertThat(percentile.at("measurements").path(0).path("value").asDouble()).isPositive();
        }
    }

    @Test
    void theRiskClientsLatencyIsRecordedPerCall() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> {
            sleep(Duration.ofMillis(300));
            return Optional.of(RiskDecision.APPROVE);
        });
        Timer before = timer(RISK_CLIENT);

        createPayment(merchant, UUID.randomUUID().toString(), cardPayment(20_000, "card_ok"));

        Timer recorded = timer(RISK_CLIENT).since(before);
        assertThat(recorded.count()).isEqualTo(1);
        assertThat(recorded.meanSeconds()).isBetween(0.3, 1.0);
    }

    /** The timer as the actuator exports it; zeroes while nothing has been recorded. */
    private Timer timer(String name) {
        Http.Response metric = http().get("/actuator/metrics/" + name);
        if (metric.status() == 404) {
            return new Timer(0, 0);
        }
        assertThat(metric.status()).as(metric.text()).isEqualTo(200);
        assertThat(metric.string("baseUnit")).isEqualTo("seconds");
        return new Timer(
                (long) statistic(metric, "COUNT"), statistic(metric, "TOTAL_TIME"));
    }

    private static double statistic(Http.Response metric, String statistic) {
        for (var measurement : metric.at("measurements")) {
            if (statistic.equals(measurement.path("statistic").asString())) {
                return measurement.path("value").asDouble();
            }
        }
        throw new AssertionError(statistic + " missing: " + metric.text());
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
