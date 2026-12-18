package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * The circuit breaker around the risk call (#99, ADR 0012): after repeated failures it opens, and
 * the fallback then applies at once, without asking the risk service or waiting for the deadline;
 * once it has been open a while, one probe goes through, and a decision closes it again.
 *
 * <p>Its application context is its own, so its breaker touches no other test: it opens after 3
 * failures in a row and probes after 1 s, with the real 100 ms deadline.
 */
@DirtiesContext
@TestPropertySource(
        properties = {
            "plumb.orchestrator.risk.deadline=100ms",
            "plumb.orchestrator.risk.circuit-breaker.failure-threshold=3",
            "plumb.orchestrator.risk.circuit-breaker.open-for=1s"
        })
class RiskCircuitBreakerTest extends OrchestratorTestBase {

    @Test
    void theCircuitOpensAfterRepeatedFailuresThenFallbacksSkipTheWaitUntilAProbeCloses() throws Exception {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> RiskFallbackTest.later(RiskDecision.APPROVE));
        for (int i = 0; i < 3; i++) {
            assertThat(reason(create(merchant))).isEqualTo("RISK_TIMEOUT");
        }

        // Open: the risk service isn't asked, so there is no deadline to wait for.
        Http.Response open = create(merchant);

        assertThat(reason(open)).isEqualTo("RISK_CIRCUIT_OPEN");
        JsonNode outcome = open.at("attempts").get(0).path("riskOutcome");
        assertThat(outcome.path("value").asString()).isEqualTo("step_up");
        assertThat(outcome.path("fallback").asBoolean()).isTrue();
        assertThat(risk.requests(merchant.id())).hasSize(3);

        // Risk recovers. Past the open period, a probe goes through and closes the breaker.
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.APPROVE));
        Thread.sleep(1_100);
        Http.Response probe = create(merchant);
        Http.Response after = create(merchant);

        for (Http.Response created : java.util.List.of(probe, after)) {
            assertThat(created.status()).as(created.text()).isEqualTo(201);
            JsonNode decided = created.at("attempts").get(0).path("riskOutcome");
            assertThat(decided.path("value").asString()).isEqualTo("approve");
            assertThat(decided.path("fallback").asBoolean()).isFalse();
        }
        assertThat(risk.requests(merchant.id())).hasSize(5);
    }

    private Http.Response create(Merchant merchant) {
        return createPayment(merchant, UUID.randomUUID().toString(), cardPayment(10_000, "card_ok"));
    }

    private static String reason(Http.Response created) {
        return created.at("attempts").get(0).path("riskOutcome").path("reason").asString();
    }
}
