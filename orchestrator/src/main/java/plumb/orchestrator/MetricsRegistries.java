package plumb.orchestrator;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The in-memory registry next to the Prometheus one. {@code /actuator/prometheus} (the load test's
 * source, whole-run histograms) comes from the Prometheus registry, which doesn't publish the
 * client-side percentiles; {@code /actuator/metrics/...percentile?tag=phi:0.99} comes from this one.
 */
@Configuration(proxyBeanMethods = false)
class MetricsRegistries {

    @Bean
    SimpleMeterRegistry simpleMeterRegistry() {
        return new SimpleMeterRegistry();
    }
}
