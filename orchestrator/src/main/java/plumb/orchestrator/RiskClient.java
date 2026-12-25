package plumb.orchestrator;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The risk service (ADR 0010): asked for an attempt's risk decision, it answers with one, or with
 * none when its reply is unusable; it may also be slow or throw. Callers go through {@link
 * RiskCheck}, which holds the deadline, the circuit breaker and the fallback policy of ADR 0012.
 * The service's implementation is {@link HttpRiskClient}; the tests' is an in-process stub ({@link
 * RiskStub}). Chosen by {@code plumb.orchestrator.risk.client}.
 */
interface RiskClient {

    /** What the risk service scores: the attempt, which it may be asked about again. */
    record RiskRequest(
            UUID attemptId,
            UUID paymentId,
            String merchantId,
            int attemptNumber,
            Method method,
            long amount,
            String pspToken) {}

    /** The risk service's decision: the rule set that made it and the reason codes it logged. */
    record RiskReply(RiskDecision decision, String ruleSet, List<String> reasonCodes) {}

    Optional<RiskReply> decide(RiskRequest request);
}
