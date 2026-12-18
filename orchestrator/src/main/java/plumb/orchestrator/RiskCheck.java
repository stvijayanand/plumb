package plumb.orchestrator;

import jakarta.annotation.PreDestroy;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * An attempt's risk outcome (ADRs 0010 and 0012): the risk service's decision if it gives one
 * within the deadline (100 ms), else the fallback policy's outcome for the payment's method and
 * amount, flagged as a fallback with why: {@code RISK_TIMEOUT}, {@code RISK_ERROR} (an error or an
 * unreadable reply) or {@code RISK_CIRCUIT_OPEN}. The call is never retried. A circuit breaker sits
 * around it: once open, the fallback applies at once, without the wait.
 *
 * <p>A call past the deadline is left to finish on its own thread: its decision reaches the risk
 * service's decision log, and nothing here applies it.
 */
@Component
class RiskCheck {

    static final String RISK_TIMEOUT = "RISK_TIMEOUT";
    static final String RISK_ERROR = "RISK_ERROR";
    static final String RISK_CIRCUIT_OPEN = "RISK_CIRCUIT_OPEN";

    private static final Logger log = LoggerFactory.getLogger(RiskCheck.class);

    private final RiskClient client;
    private final OrchestratorProperties.Risk properties;
    private final CircuitBreaker breaker;
    private final ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();

    RiskCheck(RiskClient client, OrchestratorProperties properties) {
        this.client = client;
        this.properties = properties.risk();
        this.breaker =
                new CircuitBreaker(
                        this.properties.circuitBreaker().failureThreshold(),
                        this.properties.circuitBreaker().openFor(),
                        System::nanoTime);
    }

    Payments.RiskOutcome outcome(RiskClient.RiskRequest request) {
        if (!breaker.allows()) {
            return fallback(request, RISK_CIRCUIT_OPEN);
        }
        Future<Optional<RiskDecision>> call = calls.submit(() -> client.decide(request));
        Optional<RiskDecision> decision;
        try {
            decision = call.get(properties.deadline().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            breaker.failure();
            log.warn("No risk decision for attempt {} within {}", request.attemptId(), properties.deadline());
            return fallback(request, RISK_TIMEOUT);
        } catch (ExecutionException e) {
            breaker.failure();
            log.warn("Risk call for attempt {} failed", request.attemptId(), e.getCause());
            return fallback(request, RISK_ERROR);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fallback(request, RISK_ERROR);
        }
        if (decision.isEmpty()) {
            breaker.failure();
            log.warn("Unreadable risk reply for attempt {}", request.attemptId());
            return fallback(request, RISK_ERROR);
        }
        breaker.success();
        return Payments.RiskOutcome.decided(decision.get());
    }

    /**
     * The fallback policy (ADR 0012): card → step up; ACH → approve up to the cap, decline above
     * it, which ends the attempt {@code RISK_UNAVAILABLE}.
     */
    private Payments.RiskOutcome fallback(RiskClient.RiskRequest request, String reason) {
        OrchestratorProperties.FallbackPolicy policy = properties.fallbackPolicy();
        RiskDecision value =
                switch (request.method()) {
                    case CARD -> RiskDecision.STEP_UP;
                    case ACH -> request.amount() <= policy.achCap() ? RiskDecision.APPROVE : RiskDecision.DECLINE;
                };
        return Payments.RiskOutcome.fallback(value, policy.version(), reason);
    }

    @PreDestroy
    void close() {
        calls.shutdownNow();
    }
}
