package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * Rechecks of a payment still waiting on a webhook-only PSP fact (#119): here the ACH wait is one
 * business day, shorter than the PSP takes, so the first query finds the debit still processing.
 * It is asked again each day; once it has succeeded, it is still asked each day until the return
 * window closes, so a return the PSP reports after the first query, its webhook lost, is
 * recovered too. PSP A drops every webhook. The context is its own, closed after the class.
 */
@DirtiesContext
@TestPropertySource(
        properties = {
            "plumb.orchestrator.clock.fact-patience=200ms",
            "plumb.orchestrator.sweeper.webhook-waits.ach-business-days=1"
        })
class WebhookRecheckTest extends OrchestratorTestBase {

    @AfterEach
    void clearChaos() {
        Simulators.PSP_A.admin().clearChaos();
    }

    @Test
    void aReturnThePspReportsAfterTheFirstQueryOfTheSucceededDebitIsRecoveredByALaterOne() {
        clockToAMonday();
        Simulators.PSP_A.admin().chaos("{\"seed\":1,\"dropWebhookRate\":1.0}");
        Merchant merchant = newMerchant("established");
        Http.Response created = createPayment(merchant, UUID.randomUUID().toString(), achPayment(20_000, "bank_returned_r01"));
        String paymentId = created.string("id");

        // Queried Tuesday: processing. Wednesday it succeeds at the PSP, Friday it is returned.
        advanceClock("P3DT10H");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("succeeded");

        advanceClock("P4D");

        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("returned");
        List<String> kinds = ledgerEvents(merchant.id()).stream().map(e -> e.payload().path("kind").asString()).toList();
        assertThat(kinds).containsExactly("CAPTURE", "PAYER_ACH_RETURN");
    }
}
