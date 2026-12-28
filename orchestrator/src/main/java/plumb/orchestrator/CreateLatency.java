package plumb.orchestrator;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * The create-payment latency of design doc section 10: a request's time without the time spent in
 * {@link PspGateway} calls, so a slow PSP doesn't move it. Exported as {@value #METRIC}, a timer in
 * seconds with the 0.5, 0.95 and 0.99 percentiles, one recording per create request that reaches
 * the payment flow (a request rejected for its shape is not one).
 *
 * <p>The PSP time is added up by {@link #timed}, the wrapper {@link PspCalls} puts around the
 * gateway, on the request's thread (every PSP call of a create runs on it); a call on a thread that
 * isn't measuring a create, the capture worker's, say, adds to nothing.
 */
@Component
class CreateLatency {

    static final String METRIC = "payments.create.duration";

    private final Timer timer;
    private final ThreadLocal<long[]> pspNanos = new ThreadLocal<>();

    CreateLatency(MeterRegistry registry) {
        this.timer =
                Timer.builder(METRIC)
                        .description("Create-payment latency, excluding PspGateway time")
                        .publishPercentiles(0.5, 0.95, 0.99)
                        .publishPercentileHistogram()
                        .register(registry);
    }

    /** Runs a create request and records how long it took without its PSP calls. */
    <T> T measure(Supplier<T> create) {
        long[] psp = {0};
        long started = System.nanoTime();
        pspNanos.set(psp);
        try {
            return create.get();
        } finally {
            pspNanos.remove();
            timer.record(Duration.ofNanos(Math.max(0, System.nanoTime() - started - psp[0])));
        }
    }

    /** The gateway, with each call's time held back from the create request it is part of. */
    PspGateway timed(PspGateway gateway) {
        return (PspGateway)
                Proxy.newProxyInstance(
                        PspGateway.class.getClassLoader(),
                        new Class<?>[] {PspGateway.class},
                        (proxy, method, args) -> {
                            long started = System.nanoTime();
                            try {
                                return method.invoke(gateway, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            } finally {
                                long[] psp = pspNanos.get();
                                if (psp != null) {
                                    psp[0] += System.nanoTime() - started;
                                }
                            }
                        });
    }
}
