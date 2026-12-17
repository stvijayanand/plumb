package plumb.orchestrator;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * The risk stub as tests script it, per merchant: each test uses a merchant of its own, so its
 * script touches no other test. A merchant with no script is approved, as by the stub the
 * application runs with. Every request is recorded.
 */
@Primary
@Component
class ScriptedRiskClient implements RiskClient {

    private final Map<String, Function<RiskRequest, Optional<RiskDecision>>> scripts =
            new ConcurrentHashMap<>();
    private final List<RiskRequest> requests = new CopyOnWriteArrayList<>();

    /** Answers the merchant's risk requests with {@code script} from now on. */
    void script(String merchantId, Function<RiskRequest, Optional<RiskDecision>> script) {
        scripts.put(merchantId, script);
    }

    /** The merchant's risk requests so far, oldest first. */
    List<RiskRequest> requests(String merchantId) {
        return requests.stream().filter(r -> r.merchantId().equals(merchantId)).toList();
    }

    @Override
    public Optional<RiskDecision> decide(RiskRequest request) {
        requests.add(request);
        return scripts.getOrDefault(request.merchantId(), r -> Optional.of(RiskDecision.APPROVE))
                .apply(request);
    }
}
