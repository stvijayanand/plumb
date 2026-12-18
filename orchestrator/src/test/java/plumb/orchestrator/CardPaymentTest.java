package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import plumb.ledger.CaptureRecord;
import plumb.outbox.OutboxEvent;
import tools.jackson.databind.JsonNode;

/**
 * The tracer bullet (#93): an approved card payment is authorized at the PSP configured for card
 * (PSP A), captured in full by the capture worker, and recorded by the ledger.
 */
class CardPaymentTest extends OrchestratorTestBase {

    @Test
    void anApprovedCardPaymentIsAuthorizedThenCapturedInFull() {
        Merchant merchant = newMerchant("new");

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(100_000, "card_ok"));

        assertThat(created.status()).as(created.text()).isEqualTo(201);
        assertThat(created.string("state")).isEqualTo("authorized");
        assertThat(created.number("amount")).isEqualTo(100_000);
        assertThat(created.number("amounts", "authorized")).isEqualTo(100_000);
        JsonNode attempt = created.at("attempts").get(0);
        assertThat(attempt.path("number").asInt()).isEqualTo(1);
        assertThat(attempt.path("psp").asString()).isEqualTo("psp-a");
        assertThat(attempt.path("riskOutcome").path("value").asString()).isEqualTo("approve");
        assertThat(attempt.path("riskOutcome").path("fallback").asBoolean()).isFalse();

        Http.Response captured = awaitState(merchant, created.string("id"), "captured");

        assertThat(captured.number("amounts", "captured")).isEqualTo(100_000);
        assertThat(captured.at("attempts").get(0).path("state").asString()).isEqualTo("captured");
        String attemptId = attempt.path("id").asString();
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "captured");
        assertThat(Simulators.PSP_B.admin().factTypes(attemptId)).isEmpty();
    }

    @Test
    void theLedgerShowsThePendingEntryClosedByOneCaptureWithTheTiersTermsAndBothFees() {
        LocalDate monday = clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(100_000, "card_ok"))
                        .string("id");
        awaitState(merchant, paymentId, "captured");

        List<OutboxEvent> entries = ledgerEvents(merchant.id());
        assertThat(entries).extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE");
        JsonNode pending = entries.get(0).payload();
        JsonNode capture = entries.get(1).payload();
        assertThat(pending.path("business_key").asString()).isEqualTo("payment:" + paymentId + ":authorization");
        assertThat(capture.path("closed_pending_entry").asString()).isEqualTo(pending.path("entry_id").asString());
        // The design doc's worked example: $1,000, a 4% platform fee and a 3% PSP fee.
        assertThat(lines(capture))
                .containsExactlyInAnyOrder(
                        "DEBIT PSP_CLEARING psp-a 100000",
                        "CREDIT UNSETTLED " + merchant.id() + " 100000",
                        "DEBIT UNSETTLED " + merchant.id() + " 4000",
                        "CREDIT PLATFORM_FEE_REVENUE platform 4000",
                        "DEBIT PSP_FEE_EXPENSE platform 3000",
                        "CREDIT PSP_CLEARING psp-a 3000");

        // A new merchant: T+7 business days and a 10% risk reserve. The PSP captured on a Monday
        // (as Monday 4 January 2027), so the capture matures on the Wednesday a week later (the
        // 13th).
        CaptureRecord record = transactions.execute(status -> ledger.capture(paymentId).orElseThrow());
        assertThat(record.capturedOn()).isEqualTo(monday);
        assertThat(record.maturityDate()).isEqualTo(monday.plusDays(9));
        assertThat(record.reservePercentage()).isEqualByComparingTo(BigDecimal.TEN);
    }

    @Test
    void anEstablishedMerchantsCaptureCarriesItsTerms() {
        LocalDate monday = clockToAMonday();
        Merchant merchant = newMerchant("established");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(12_345, "card_ok"))
                        .string("id");
        awaitState(merchant, paymentId, "captured");

        CaptureRecord record = transactions.execute(status -> ledger.capture(paymentId).orElseThrow());
        // T+2 business days from Monday, so Wednesday, and no reserve.
        assertThat(record.maturityDate()).isEqualTo(monday.plusDays(2));
        assertThat(record.reservePercentage()).isEqualByComparingTo(BigDecimal.ZERO);
        // Fees round half up to the cent: 4% of $123.45 is 493.8 cents, 3% is 370.35.
        assertThat(lines(ledgerEvents(merchant.id()).get(1).payload()))
                .contains("CREDIT PLATFORM_FEE_REVENUE platform 494", "DEBIT PSP_FEE_EXPENSE platform 370");
    }

    @Test
    void anAuthorizeThatEndsInAnythingButAnAuthorizationIsNeverAnsweredAsCreated() {
        // Declines are handled by a later ticket; until then the payment stays in flight.
        Merchant merchant = newMerchant("new");
        String key = UUID.randomUUID().toString();
        String body = cardPayment(5_000, "card_hard_decline");

        Http.Response created = createPayment(merchant, key, body);

        assertThat(created.status()).isEqualTo(202);
        assertThat(created.string("state")).isEqualTo("authorizing");
        assertThat(createPayment(merchant, key, body).status()).isEqualTo(202);
    }

    private static List<String> lines(JsonNode entry) {
        return entry.path("lines").valueStream()
                .map(
                        line ->
                                line.path("side").asString()
                                        + " "
                                        + line.path("account_type").asString()
                                        + " "
                                        + line.path("account_owner").asString()
                                        + " "
                                        + line.path("amount").asLong())
                .toList();
    }
}
