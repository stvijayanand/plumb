package plumb.orchestrator;

import java.util.Optional;
import java.util.UUID;

/**
 * The risk service (ADR 0010): asked for an attempt's risk decision, it answers with one, or with
 * none when its reply is unreadable; it may also be slow or throw. Callers go through {@link
 * RiskCheck}, which holds the deadline, the circuit breaker and the fallback policy of ADR 0012.
 * Phase 2's implementation is an in-process stub ({@link RiskStub}); Phase 3 replaces only the
 * stub.
 */
interface RiskClient {

    /** What the risk service scores: the attempt, which it may be asked about again. */
    record RiskRequest(UUID attemptId, UUID paymentId, String merchantId, Method method, long amount) {}

    Optional<RiskDecision> decide(RiskRequest request);
}
