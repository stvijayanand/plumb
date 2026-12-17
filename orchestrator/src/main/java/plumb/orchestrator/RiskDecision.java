package plumb.orchestrator;

/** What the risk service decided for an attempt (ADR 0010). */
enum RiskDecision {
    APPROVE,
    STEP_UP,
    REVIEW,
    DECLINE;

    String wireName() {
        return name().toLowerCase();
    }
}
