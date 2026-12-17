package plumb.orchestrator;

import java.util.Optional;
import java.util.UUID;

/**
 * Asks the risk service for an attempt's risk decision (ADR 0010). Empty means no decision: a
 * timeout, an error or an unreadable reply, for which the fallback policy of ADR 0012 applies.
 * Phase 2's implementation is an in-process stub; Phase 3 replaces only the stub.
 */
interface RiskClient {

    /** What the risk service scores: the attempt, which it may be asked about again. */
    record RiskRequest(UUID attemptId, UUID paymentId, String merchantId, Method method, long amount) {}

    Optional<RiskDecision> decide(RiskRequest request);
}
