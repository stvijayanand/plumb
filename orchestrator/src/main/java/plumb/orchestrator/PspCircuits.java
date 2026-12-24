package plumb.orchestrator;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Duration;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Each PSP's health (ADR 0008, #137): one {@link CircuitBreaker} per PSP, with that PSP's settings.
 * Every call on a PSP {@linkplain #report reports} its result, pinned calls and the sweeper's
 * queries included; only the {@link PspRouter} {@linkplain #allows asks} whether a PSP may take a
 * new attempt. A call on an existing attempt goes to its PSP whatever the circuit says.
 *
 * <p>Each PSP's circuit state is exported as {@value #METRIC}, tagged {@code psp}: {@value #CLOSED}
 * closed, {@value #HALF_OPEN} half-open (a probe is out), {@value #OPEN} open. Each change is
 * logged.
 */
@Component
class PspCircuits implements MeterBinder {

    static final String METRIC = "psp.circuit.state";
    static final double CLOSED = 0;
    static final double HALF_OPEN = 1;
    static final double OPEN = 2;

    private static final Logger log = LoggerFactory.getLogger(PspCircuits.class);

    private final Map<String, CircuitBreaker> breakers;

    PspCircuits(OrchestratorProperties properties) {
        this.breakers =
                properties.pspNames().stream()
                        .collect(Collectors.toUnmodifiableMap(Function.identity(), name -> breaker(name, properties)));
    }

    private static CircuitBreaker breaker(String psp, OrchestratorProperties properties) {
        OrchestratorProperties.CircuitBreakerSettings settings = properties.psp(psp).circuitBreaker();
        // A probe's call, its NotExecutedRetry resends included, can run up to twice the PSP
        // timeout: only past that, or past open-for if longer, is it presumed never sent.
        Duration pspCallAtMost = properties.pspTimeout().multipliedBy(2);
        Duration probeLostAfter =
                settings.openFor().compareTo(pspCallAtMost) > 0 ? settings.openFor() : pspCallAtMost;
        return new CircuitBreaker(
                settings.failureThreshold(),
                settings.openFor(),
                probeLostAfter,
                System::nanoTime,
                state -> log.warn("PSP {} circuit is now {}", psp, state.name().toLowerCase().replace('_', ' ')));
    }

    /**
     * Whether the router may send a new attempt to the PSP now. A yes while the circuit is half-open
     * makes that attempt's call the probe.
     */
    boolean allows(String psp) {
        return breaker(psp).allows();
    }

    /**
     * Feeds the PSP's breaker one call's result: {@link PspResult.Unknown} (a timeout, a reset, a
     * 5xx) is a failure; {@link PspResult.NotExecutedRetry} is neither, nothing having run; any
     * other answer is a success.
     */
    void report(String psp, PspResult result) {
        switch (result) {
            case PspResult.Unknown unknown -> breaker(psp).failure();
            case PspResult.NotExecutedRetry retry -> {}
            default -> breaker(psp).success();
        }
    }

    private CircuitBreaker breaker(String psp) {
        CircuitBreaker breaker = breakers.get(psp);
        if (breaker == null) {
            throw new IllegalArgumentException("No PSP named " + psp);
        }
        return breaker;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        breakers.forEach(
                (psp, breaker) ->
                        Gauge.builder(METRIC, breaker, PspCircuits::value)
                                .description("The PSP's circuit state: 0 closed, 1 half-open, 2 open")
                                .tag("psp", psp)
                                .register(registry));
    }

    private static double value(CircuitBreaker breaker) {
        return switch (breaker.state()) {
            case CLOSED -> CLOSED;
            case HALF_OPEN -> HALF_OPEN;
            case OPEN -> OPEN;
        };
    }
}
