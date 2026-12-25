package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.beans.factory.annotation.Autowired;
import plumb.outbox.OutboxEvent;
import tools.jackson.databind.JsonNode;

/**
 * The risk decision's rule set and reason codes (#148): committed in T2 with the rest of the risk
 * outcome and carried by {@code attempt.updated} v3, and never in an API response.
 */
class RiskReasonCodesTest extends OrchestratorTestBase {

    @Autowired JdbcClient jdbc;

    @Test
    void theRuleSetAndReasonCodesAreCommittedInT2AndInTheAttemptEventButNotInTheApi() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.STEP_UP));
        risk.reasonCodes(merchant.id(), List.of("GEO_MISMATCH", "VELOCITY_ELEVATED"));

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(100_000, "card_ok"));
        String paymentId = created.string("id");

        // In T2.
        Object[] row =
                jdbc.sql("SELECT risk_rule_set, risk_reason_codes FROM attempt WHERE payment_id = ?")
                        .param(UUID.fromString(paymentId))
                        .query((rs, n) -> new Object[] {rs.getString(1), rs.getArray(2).getArray()})
                        .single();
        assertThat(row[0]).isEqualTo(RiskStub.RULE_SET);
        assertThat((String[]) row[1]).containsExactly("GEO_MISMATCH", "VELOCITY_ELEVATED");

        // In attempt.updated v3, from the first change that carries the outcome on.
        OutboxEvent decided =
                paymentEvents(paymentId).stream()
                        .filter(e -> e.type().equals("attempt.updated"))
                        .filter(e -> !e.payload().path("risk_outcome").isNull())
                        .findFirst()
                        .orElseThrow();
        assertThat(decided.schemaVersion()).isEqualTo(3);
        JsonNode outcome = decided.payload().path("risk_outcome");
        assertThat(outcome.path("rule_set").asString()).isEqualTo(RiskStub.RULE_SET);
        assertThat(outcome.path("reason_codes").valueStream().map(JsonNode::asString))
                .containsExactly("GEO_MISMATCH", "VELOCITY_ELEVATED");

        // Not in any response.
        for (String text : List.of(created.text(), getPayment(merchant, paymentId).text())) {
            assertThat(text).doesNotContain("ruleSet", "rule_set", "reasonCodes", "reason_codes", "GEO_MISMATCH");
        }
    }

    @Test
    void aFallbackHasNoRuleSetAndNoReasonCodes() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.empty());

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(100_000, "card_ok"));

        JsonNode outcome =
                paymentEvents(created.string("id")).stream()
                        .filter(e -> e.type().equals("attempt.updated"))
                        .map(e -> e.payload().path("risk_outcome"))
                        .filter(o -> !o.isNull())
                        .findFirst()
                        .orElseThrow();
        assertThat(outcome.path("reason").asString()).isEqualTo("RISK_ERROR");
        assertThat(outcome.path("rule_set").isNull()).isTrue();
        assertThat(outcome.path("reason_codes").size()).isZero();
    }
}
