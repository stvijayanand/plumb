package plumb.orchestrator;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.springframework.stereotype.Component;

/**
 * Phase 2's risk service: an in-process stub that approves every attempt unless scripted. A script
 * is set per merchant and answers each of the merchant's attempts as it likes: any risk decision,
 * after a delay (past the deadline, say), by throwing (an error), or with no decision (an
 * unreadable reply). The deadline, the circuit breaker and the fallback policy sit outside it, in
 * {@link RiskCheck}; Phase 3 replaces only the stub.
 *
 * <p>Like the risk service, it keeps a decision log: every decision it made, including one that
 * came too late to be applied. Only scripted merchants' requests and decisions are kept, so an
 * unscripted run keeps nothing.
 */
@Component
class RiskStub implements RiskClient {

    /** A decision the stub made for an attempt. */
    record LoggedDecision(RiskRequest request, RiskDecision decision) {}

    private final Map<String, Function<RiskRequest, Optional<RiskDecision>>> scripts =
            new ConcurrentHashMap<>();
    private final List<RiskRequest> requests = new CopyOnWriteArrayList<>();
    private final List<LoggedDecision> decisions = new CopyOnWriteArrayList<>();

    /** Answers the merchant's risk requests with {@code script} from now on. */
    void script(String merchantId, Function<RiskRequest, Optional<RiskDecision>> script) {
        scripts.put(merchantId, script);
    }

    /** The merchant's risk requests so far, oldest first. */
    List<RiskRequest> requests(String merchantId) {
        return requests.stream().filter(r -> r.merchantId().equals(merchantId)).toList();
    }

    /** The decisions logged for the merchant's attempts so far, oldest first. */
    List<LoggedDecision> decisions(String merchantId) {
        return decisions.stream().filter(d -> d.request().merchantId().equals(merchantId)).toList();
    }

    @Override
    public Optional<RiskDecision> decide(RiskRequest request) {
        Function<RiskRequest, Optional<RiskDecision>> script = scripts.get(request.merchantId());
        if (script == null) {
            return Optional.of(RiskDecision.APPROVE);
        }
        requests.add(request);
        Optional<RiskDecision> decision = script.apply(request);
        decision.ifPresent(d -> decisions.add(new LoggedDecision(request, d)));
        return decision;
    }
}
