package plumb.orchestrator;

import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Phase 2's risk service: an in-process stub that approves every attempt. Scripting it per attempt
 * (other decisions, a delay past the deadline, an error) comes with the tickets that need it.
 */
@Component
class ApprovingRiskClient implements RiskClient {

    @Override
    public Optional<RiskDecision> decide(RiskRequest request) {
        return Optional.of(RiskDecision.APPROVE);
    }
}
