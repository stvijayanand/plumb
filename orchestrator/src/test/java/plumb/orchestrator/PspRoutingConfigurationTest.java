package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * PSP routing's settings (#136): the orchestrator doesn't start if a method has no PSP that supports
 * it, or if its routing names a PSP that is unknown or doesn't support it.
 */
class PspRoutingConfigurationTest {

    @Configuration
    @EnableConfigurationProperties(OrchestratorProperties.class)
    static class Settings {}

    private final ApplicationContextRunner orchestrator =
            new ApplicationContextRunner()
                    .withUserConfiguration(Settings.class)
                    .withPropertyValues(
                            "plumb.orchestrator.clock-start=2027-01-04T15:00:00Z",
                            "plumb.orchestrator.capture-worker.interval=1s",
                            "plumb.orchestrator.psps.psp-a.url=http://localhost:8081",
                            "plumb.orchestrator.psps.psp-a.webhook-secret=whsec_a",
                            "plumb.orchestrator.psps.psp-a.methods=card",
                            "plumb.orchestrator.psps.psp-b.url=http://localhost:8082",
                            "plumb.orchestrator.psps.psp-b.webhook-secret=whsec_b",
                            "plumb.orchestrator.psps.psp-b.methods=card, ach",
                            "plumb.orchestrator.routing.card=psp-a, psp-b",
                            "plumb.orchestrator.routing.ach=psp-b");

    @Test
    void itStartsWhenEveryMethodIsRoutedToPspsThatSupportIt() {
        orchestrator.run(context -> {
            assertThat(context).hasNotFailed();
            OrchestratorProperties properties = context.getBean(OrchestratorProperties.class);
            assertThat(properties.routing(Method.CARD)).containsExactly("psp-a", "psp-b");
            assertThat(properties.routing(Method.ACH)).containsExactly("psp-b");
        });
    }

    @Test
    void itDoesNotStartWhenNoPspSupportsAMethod() {
        orchestrator
                .withPropertyValues("plumb.orchestrator.psps.psp-b.methods=card", "plumb.orchestrator.routing.ach=psp-b")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("No PSP in plumb.orchestrator.psps supports ach"));
    }

    @Test
    void itDoesNotStartWhenRoutingNamesAPspThatDoesNotSupportTheMethod() {
        orchestrator
                .withPropertyValues("plumb.orchestrator.routing.ach=psp-a, psp-b")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("plumb.orchestrator.routing.ach names psp-a, which does not support ach"));
    }

    @Test
    void itDoesNotStartWhenRoutingNamesAnUnknownPsp() {
        orchestrator
                .withPropertyValues("plumb.orchestrator.routing.card=psp-a, psp-c")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("plumb.orchestrator.routing.card names psp-c, which is not a configured PSP"));
    }

    @Test
    void itDoesNotStartWhenAMethodHasNoRouting() {
        orchestrator
                .withPropertyValues("plumb.orchestrator.routing.ach=")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("plumb.orchestrator.routing.ach names no PSP"));
    }
}
