package plumb.orchestrator;

import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Picks the PSP an attempt goes to (ADR 0008), in T2, once its risk outcome sends it on to a PSP:
 * the first PSP configured for the method that supports it and whose circuit lets it through
 * ({@link PspCircuits}), so the primary unless its circuit is open. Nothing after T2 asks the
 * router; every later call on the attempt stays with the PSP it picked.
 *
 * <p>With every eligible circuit open the attempt goes to the primary for now (#138 ends it
 * {@code PSP_UNAVAILABLE} instead).
 */
@Component
class PspRouter {

    private final OrchestratorProperties properties;
    private final PspCircuits circuits;

    PspRouter(OrchestratorProperties properties, PspCircuits circuits) {
        this.properties = properties;
        this.circuits = circuits;
    }

    /** The PSP a new attempt of a {@code method} payment goes to. */
    String route(Method method) {
        List<String> eligible =
                properties.routing(method).stream()
                        .filter(name -> properties.psp(name).supports(method))
                        .toList();
        if (eligible.isEmpty()) {
            throw new IllegalStateException("No PSP supports " + method.wireName());
        }
        // In order, and asking each circuit only until one lets the attempt through: a half-open
        // circuit that says yes has made this attempt its probe.
        return eligible.stream().filter(circuits::allows).findFirst().orElse(eligible.getFirst());
    }
}
