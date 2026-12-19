package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import plumb.ledger.CaptureRecord;
import tools.jackson.databind.JsonNode;

/**
 * ACH payments (#98), on the ACH transition table of design doc section 6: an approved ACH payment
 * is submitted to the PSP configured for ACH (PSP A), keyed {@code <attempt id>:submit}, and waits
 * in <i>processing</i> until the PSP's <i>debit succeeded</i> fact, which the clock advance brings
 * two business days later. ACH has no authorization: the ledger records the success as a capture
 * with no pending entry.
 */
class AchPaymentTest extends OrchestratorTestBase {

    @Test
    void anApprovedAchPaymentReachesSucceededOnceTheClockPassesAchProcessingWithOneCaptureEntry() {
        LocalDate monday = clockToAMonday();
        Merchant merchant = newMerchant("new");

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(100_000, "bank_ok"));

        assertThat(created.status()).as(created.text()).isEqualTo(201);
        assertThat(created.string("method")).isEqualTo("ach");
        assertThat(created.string("state")).isEqualTo("processing");
        JsonNode attempt = created.at("attempts").get(0);
        assertThat(attempt.path("psp").asString()).isEqualTo("psp-a");
        assertThat(attempt.path("state").asString()).isEqualTo("processing");
        assertThat(attempt.path("riskOutcome").path("value").asString()).isEqualTo("approve");
        String paymentId = created.string("id");
        String attemptId = attempt.path("id").asString();
        assertThat(ledgerEvents(merchant.id())).isEmpty();

        // Monday 15:00 succeeds Wednesday 15:00.
        Http.Response advanced = advanceClock("P3D");

        assertThat(advanced.status()).as(advanced.text()).isEqualTo(200);
        Http.Response succeeded = getPayment(merchant, paymentId);
        assertThat(succeeded.string("state")).isEqualTo("succeeded");
        assertThat(succeeded.number("amounts", "captured")).isEqualTo(100_000);
        assertThat(succeeded.at("attempts").get(0).path("state").asString()).isEqualTo("succeeded");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId))
                .containsExactly("debit_processing", "debit_succeeded");
        assertThat(paymentEvents(paymentId))
                .extracting(e -> e.payload().path("state").asString())
                .containsExactly(
                        "created", "created", "submitting", "submitting", "processing", "processing",
                        "succeeded", "succeeded");
        List<JsonNode> entries =
                ledgerEvents(merchant.id()).stream().map(e -> e.payload()).toList();
        assertThat(entries).extracting(e -> e.path("kind").asString()).containsExactly("CAPTURE");
        assertThat(entries.get(0).path("closed_pending_entry").isNull()
                        || entries.get(0).path("closed_pending_entry").isMissingNode())
                .as("no pending entry to close: %s", entries.get(0))
                .isTrue();
        // The design doc's worked example: $1,000, a 4% platform fee and a 3% PSP fee.
        assertThat(lines(entries.get(0)))
                .containsExactlyInAnyOrder(
                        "DEBIT PSP_CLEARING psp-a 100000",
                        "CREDIT UNSETTLED " + merchant.id() + " 100000",
                        "DEBIT UNSETTLED " + merchant.id() + " 4000",
                        "CREDIT PLATFORM_FEE_REVENUE platform 4000",
                        "DEBIT PSP_FEE_EXPENSE platform 3000",
                        "CREDIT PSP_CLEARING psp-a 3000");
        // capturedOn is the debit succeeded fact's UTC date, and the new tier's terms apply.
        CaptureRecord record = transactions.execute(status -> ledger.capture(paymentId).orElseThrow());
        assertThat(record.capturedOn()).isEqualTo(monday.plusDays(2));
        assertThat(record.reservePercentage()).isEqualByComparingTo(BigDecimal.TEN);
    }

    /** Cancel works until the end of the submit business day: the PSP cancels the debit. */
    @Test
    void aCancelDuringProcessingEndsCanceledWithNothingPosted() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(50_000, "bank_ok"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        String key = UUID.randomUUID().toString();

        Http.Response canceled = cancelPayment(merchant, paymentId, key);

        assertThat(canceled.status()).as(canceled.text()).isEqualTo(200);
        assertThat(canceled.string("state")).isEqualTo("canceled");
        assertThat(canceled.at("attempts").get(0).path("state").asString()).isEqualTo("canceled");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("debit_processing", "canceled");
        assertThat(paymentEvents(paymentId))
                .extracting(e -> e.payload().path("state").asString())
                .endsWith("processing", "processing", "canceling", "canceling", "canceled", "canceled");
        // Past when it would have succeeded, nothing has posted.
        advanceClock("P3D");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("canceled");
        assertThat(ledgerEvents(merchant.id())).isEmpty();
        // The saved response is what a replay gets (ADR 0007).
        assertThat(cancelPayment(merchant, paymentId, key).text()).isEqualTo(canceled.text());
    }

    /** After the submit business day the PSP has locked the debit: the payment goes on processing. */
    @Test
    void aCancelThatIsTooLateLeavesThePaymentProcessing() {
        LocalDate monday = clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(60_000, "bank_ok"))
                        .string("id");
        advanceClock("P1D");
        String key = UUID.randomUUID().toString();

        Http.Response tooLate = cancelPayment(merchant, paymentId, key);

        assertThat(tooLate.status()).as(tooLate.text()).isEqualTo(409);
        assertThat(tooLate.string("error")).isEqualTo("payment_not_cancelable");
        assertThat(tooLate.string("reason")).isEqualTo("too_late_to_cancel");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("processing");
        assertThat(paymentEvents(paymentId))
                .extracting(e -> e.payload().path("state").asString())
                .endsWith("processing", "processing", "canceling", "canceling", "processing", "processing");
        assertThat(ledgerEvents(merchant.id())).isEmpty();
        assertThat(cancelPayment(merchant, paymentId, key).text()).isEqualTo(tooLate.text());

        // The debit goes on to succeed as usual.
        advanceClock("P2D");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("succeeded");
        assertThat(ledgerEvents(merchant.id())).extracting(e -> e.payload().path("kind").asString())
                .containsExactly("CAPTURE");
        CaptureRecord record = transactions.execute(status -> ledger.capture(paymentId).orElseThrow());
        assertThat(record.capturedOn()).isEqualTo(monday.plusDays(2));
    }

    @Test
    void aCancelOfASucceededPaymentIsRejectedAndChangesNothing() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(70_000, "bank_ok"))
                        .string("id");
        advanceClock("P3D");
        Http.Response succeeded = getPayment(merchant, paymentId);
        int events = paymentEvents(paymentId).size();

        Http.Response rejected = cancelPayment(merchant, paymentId, UUID.randomUUID().toString());

        assertThat(rejected.status()).as(rejected.text()).isEqualTo(409);
        assertThat(rejected.string("error")).isEqualTo("payment_not_cancelable");
        assertThat(rejected.string("reason")).isEqualTo("succeeded");
        assertThat(getPayment(merchant, paymentId).text()).isEqualTo(succeeded.text());
        assertThat(paymentEvents(paymentId)).hasSize(events);
    }

    @Test
    void aCancelOfACardPaymentIsRejectedAndAnotherMerchantsPaymentIsNotFound() {
        Merchant merchant = newMerchant("new");
        Merchant other = newMerchant("new");
        String cardPaymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(10_000, "card_ok"))
                        .string("id");
        String achPaymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(10_000, "bank_ok"))
                        .string("id");

        Http.Response card = cancelPayment(merchant, cardPaymentId, UUID.randomUUID().toString());
        Http.Response notFound = cancelPayment(other, achPaymentId, UUID.randomUUID().toString());
        Http.Response noKey = http().post("/payments/" + achPaymentId + "/cancel", merchant.auth(), "");

        assertThat(card.status()).as(card.text()).isEqualTo(409);
        assertThat(card.string("error")).isEqualTo("payment_not_cancelable");
        assertThat(notFound.status()).as(notFound.text()).isEqualTo(404);
        assertThat(noKey.status()).isEqualTo(400);
        assertThat(noKey.string("reason")).isEqualTo("idempotency_key_required");
        assertThat(getPayment(merchant, achPaymentId).string("state")).isEqualTo("processing");
    }

    /**
     * R29 (a business payer says it never authorized the debit): the debit succeeds Wednesday, then
     * the payer's bank returns it two business days later, Friday. The return posts like a refund
     * of the whole debit, and revokes the mandate.
     */
    @Test
    void aReturnEndsReturnedAndPostsThePayerAchReturn() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(80_000, "bank_returned_r29"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        advanceClock("P5D");

        Http.Response returned = getPayment(merchant, paymentId);
        assertThat(returned.string("state")).isEqualTo("returned");
        assertThat(returned.at("attempts").get(0).path("state").asString()).isEqualTo("returned");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId))
                .containsExactly("debit_processing", "debit_succeeded", "return");
        assertThat(paymentEvents(paymentId))
                .extracting(e -> e.payload().path("state").asString())
                .endsWith("succeeded", "succeeded", "returned", "returned");
        List<JsonNode> entries = ledgerEvents(merchant.id()).stream().map(e -> e.payload()).toList();
        assertThat(entries).extracting(e -> e.path("kind").asString())
                .containsExactly("CAPTURE", "PAYER_ACH_RETURN");
        assertThat(entries.get(1).path("business_key").asString())
                .isEqualTo("payment:" + paymentId + ":ach-return");
        // The whole debit comes back out of unsettled, where it still is; both fees stay.
        assertThat(lines(entries.get(1)))
                .contains("CREDIT PSP_CLEARING psp-a 80000");
    }

    /** An unauthorized return revokes the merchant's mandate for that bank account token. */
    @Test
    void anUnauthorizedReturnRevokesTheMandateSoANewPaymentWithThatTokenIsRejected() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        createPayment(merchant, UUID.randomUUID().toString(), achPayment(20_000, "bank_returned_r29"));
        advanceClock("P5D");
        String key = UUID.randomUUID().toString();
        String body = achPayment(20_000, "bank_returned_r29");

        Http.Response rejected = createPayment(merchant, key, body);

        assertThat(rejected.status()).as(rejected.text()).isEqualTo(422);
        assertThat(rejected.string("error")).isEqualTo("mandate_revoked");
        // A business 4xx is saved and replayed (ADR 0007), and no payment was created.
        assertThat(createPayment(merchant, key, body).text()).isEqualTo(rejected.text());
        assertThat(ledgerEvents(merchant.id())).extracting(e -> e.payload().path("kind").asString())
                .containsExactly("CAPTURE", "PAYER_ACH_RETURN");
        // The mandate was the payer's authorization to this merchant: another merchant's isn't
        // revoked, and neither is this merchant's for another account.
        Merchant other = newMerchant("new");
        assertThat(createPayment(other, UUID.randomUUID().toString(), achPayment(20_000, "bank_returned_r29"))
                        .status())
                .isEqualTo(201);
        assertThat(createPayment(merchant, UUID.randomUUID().toString(), achPayment(20_000, "bank_ok")).status())
                .isEqualTo(201);
    }

    /** A return that isn't unauthorized leaves the mandate in force. */
    @Test
    void aReturnForAnotherReasonLeavesTheMandateInForce() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(20_000, "bank_returned_r02"))
                        .string("id");
        advanceClock("P5D");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("returned");

        Http.Response again =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(20_000, "bank_returned_r02"));

        assertThat(again.status()).as(again.text()).isEqualTo(201);
    }

    /**
     * R02 (account closed): the debit fails one business day after submit, before it would
     * succeed, and nothing posts. R01 is reinitiated instead (RetryTest).
     */
    @Test
    void aDebitThatFailsEndsFailedWithNothingPosted() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(30_000, "bank_debit_failed_r02"))
                        .string("id");

        advanceClock("P3D");

        Http.Response failed = getPayment(merchant, paymentId);
        assertThat(failed.string("state")).isEqualTo("failed");
        assertThat(failed.at("attempts").get(0).path("state").asString()).isEqualTo("failed");
        assertThat(ledgerEvents(merchant.id())).isEmpty();
        assertThat(createPayment(merchant, UUID.randomUUID().toString(), achPayment(30_000, "bank_debit_failed_r02"))
                        .status())
                .isEqualTo(201);
    }

    /** R10 before success: the debit fails, and the payer's unauthorized code revokes the mandate. */
    @Test
    void anUnauthorizedDebitFailureRevokesTheMandate() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(30_000, "bank_debit_failed_r10"))
                        .string("id");

        advanceClock("P3D");

        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("failed");
        assertThat(ledgerEvents(merchant.id())).isEmpty();
        Http.Response rejected =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(30_000, "bank_debit_failed_r10"));
        assertThat(rejected.status()).as(rejected.text()).isEqualTo(422);
        assertThat(rejected.string("error")).isEqualTo("mandate_revoked");
    }

    // ---- Duplicated, out-of-order and contradictory facts. ----

    /**
     * Every fact of this payment is delivered twice with the same event id, and <i>debit
     * processing</i> came in the submit's answer too: each is applied once.
     */
    @Test
    void duplicatedFactsPostNothingTwice() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(40_000, "bank_duplicate_webhooks"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        advanceClock("P3D");

        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("succeeded");
        List<JsonNode> stored = awaitInboxSettled(Simulators.PSP_A, attemptId);
        assertThat(stored).extracting(f -> f.path("type").asString())
                .containsExactly("debit_processing", "debit_succeeded");
        assertThat(outcomes(stored))
                .isIn(
                        List.of("debit_processing:ignored", "debit_succeeded:applied"),
                        List.of("debit_processing:applied", "debit_succeeded:applied"));
        assertThat(ledgerEvents(merchant.id())).extracting(e -> e.payload().path("kind").asString())
                .containsExactly("CAPTURE");
        assertThat(paymentEvents(paymentId)).hasSize(8);
    }

    /**
     * PSP A holds this payment's <i>debit processing</i> webhook until the clock next moves, after
     * the submit's answer applied it; and a late report of it, under another event id, comes after
     * <i>debit succeeded</i>. The attempt has been through <i>processing</i> both times: ignored.
     */
    @Test
    void outOfOrderFactsPostNothingTwice() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(
                        merchant, UUID.randomUUID().toString(), achPayment(45_000, "bank_out_of_order_webhooks"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        advanceClock("P3D");

        Http.Response succeeded = getPayment(merchant, paymentId);
        assertThat(succeeded.string("state")).isEqualTo("succeeded");
        awaitInboxSettled(Simulators.PSP_A, attemptId);
        String lateProcessing =
                Simulators.PSP_A.admin().facts(attemptId).get(0).toString()
                        .replaceFirst("\"eventId\":\"[^\"]*\"", "\"eventId\":\"evt_late_" + UUID.randomUUID() + "\"");
        assertThat(postSigned(lateProcessing).status()).isEqualTo(200);

        List<JsonNode> stored =
                await(
                        () -> inbox(attemptId),
                        facts -> facts.size() == 3 && facts.stream().noneMatch(f -> f.path("outcome").isNull()),
                        "the late fact applied");
        assertThat(outcomes(stored))
                .containsExactly("debit_processing:ignored", "debit_succeeded:applied", "debit_processing:ignored");
        assertThat(getPayment(merchant, paymentId).text()).isEqualTo(succeeded.text());
        assertThat(ledgerEvents(merchant.id())).extracting(e -> e.payload().path("kind").asString())
                .containsExactly("CAPTURE");
        assertThat(breakEvents(paymentId)).isEmpty();
    }

    /**
     * A return delivered again, and the same return reported under another event id, find the
     * payment <i>returned</i> already: ignored, and the payer ACH return posts once.
     */
    @Test
    void aReturnReportedAgainPostsNothingMore() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(25_000, "bank_returned_r02"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        advanceClock("P5D");
        awaitInboxSettled(Simulators.PSP_A, attemptId);
        String returnFact = Simulators.PSP_A.admin().facts(attemptId).get(2).toString();
        String sameReturnNewId =
                returnFact.replaceFirst("\"eventId\":\"[^\"]*\"", "\"eventId\":\"evt_again_" + UUID.randomUUID() + "\"");

        assertThat(postSigned(returnFact).status()).isEqualTo(200);
        assertThat(postSigned(sameReturnNewId).status()).isEqualTo(200);

        List<JsonNode> stored =
                await(() -> inbox(attemptId), facts -> facts.size() == 4 && facts.stream().noneMatch(f -> f.path("outcome").isNull()), "the second return applied");
        assertThat(outcomes(stored))
                .containsExactly("debit_processing:ignored", "debit_succeeded:applied", "return:applied", "return:ignored");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("returned");
        assertThat(ledgerEvents(merchant.id())).extracting(e -> e.payload().path("kind").asString())
                .containsExactly("CAPTURE", "PAYER_ACH_RETURN");
        assertThat(breakEvents(paymentId)).isEmpty();
    }

    /**
     * A return reported while the debit is still processing contradicts it: the debit never
     * succeeded, so it can't have been returned. A reconciliation break, and nothing changes.
     */
    @Test
    void aReturnOfADebitThatNeverSucceededRaisesABreakAndChangesNothing() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(35_000, "bank_ok"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        awaitInboxSettled(Simulators.PSP_A, attemptId);
        String forged =
                Simulators.PSP_A.admin().facts(attemptId).get(0).toString()
                        .replaceFirst("\"eventId\":\"[^\"]*\"", "\"eventId\":\"evt_forged_" + UUID.randomUUID() + "\"")
                        .replace("\"type\":\"debit_processing\"", "\"type\":\"return\",\"pspCode\":\"R29\",\"returnCategory\":\"unauthorized\"");

        assertThat(postSigned(forged).status()).isEqualTo(200);

        await(() -> breakEvents(paymentId), breaks -> breaks.size() == 1, "the break raised");
        assertThat(breakEvents(paymentId).get(0).payload().path("fact_type").asString()).isEqualTo("return");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("processing");
        assertThat(ledgerEvents(merchant.id())).isEmpty();
        // Nothing changed, the mandate included.
        assertThat(createPayment(merchant, UUID.randomUUID().toString(), achPayment(35_000, "bank_ok")).status())
                .isEqualTo(201);
    }

    private Http.Response postSigned(String fact) {
        return postWebhook("psp-a", fact, signature(Simulators.secret("psp-a"), Instant.now(), fact));
    }

    Http.Response cancelPayment(Merchant merchant, String paymentId, String idempotencyKey) {
        return http().post("/payments/" + paymentId + "/cancel", merchant.auth(idempotencyKey), "");
    }

}
