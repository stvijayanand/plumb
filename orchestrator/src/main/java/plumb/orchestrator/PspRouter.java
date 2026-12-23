package plumb.orchestrator;

import org.springframework.stereotype.Component;

/**
 * Picks the PSP an attempt goes to (ADR 0008), in T2, once its risk outcome sends it on to a PSP:
 * the first PSP configured for the method that supports it, so the primary. Nothing after T2 asks
 * the router; every later call on the attempt stays with the PSP it picked.
 */
@Component
class PspRouter {

    private final OrchestratorProperties properties;

    PspRouter(OrchestratorProperties properties) {
        this.properties = properties;
    }

    /** The PSP a new attempt of a {@code method} payment goes to. */
    String route(Method method) {
        return properties.routing(method).stream()
                .filter(name -> properties.psp(name).supports(method))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No PSP supports " + method.wireName()));
    }
}
