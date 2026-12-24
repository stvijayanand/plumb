package plumb.orchestrator;

import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Picks the PSP an attempt goes to (ADR 0008), in T2, once its risk outcome sends it on to a PSP:
 * the first PSP configured for the method that supports it and whose circuit lets it through
 * ({@link PspCircuits}), so the primary unless its circuit is open. Nothing after T2 asks the
 * router; every later call on the attempt stays with the PSP it picked.
 *
 * <p>With every eligible circuit open there is no PSP to go to (#138): the caller ends the attempt
 * {@code PSP_UNAVAILABLE}, with no PSP call.
 */
@Component
class PspRouter {

    private final OrchestratorProperties properties;
    private final PspCircuits circuits;

    PspRouter(OrchestratorProperties properties, PspCircuits circuits) {
        this.properties = properties;
        this.circuits = circuits;
    }

    /**
     * The PSP a new attempt of a {@code method} payment goes to, or none if every PSP that supports
     * the method has its circuit open.
     */
    Optional<String> route(Method method) {
        List<String> eligible =
                properties.routing(method).stream()
                        .filter(name -> properties.psp(name).supports(method))
                        .toList();
        if (eligible.isEmpty()) {
            throw new IllegalStateException("No PSP supports " + method.wireName());
        }
        // In order, and asking each circuit only until one lets the attempt through: a half-open
        // circuit that says yes has made this attempt its probe.
        return eligible.stream().filter(circuits::allows).findFirst();
    }
}
