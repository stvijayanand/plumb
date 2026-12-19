package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Refunds (#102): their own records, {@code POST /payments/{id}/refunds} from a <i>captured</i> card
 * payment or a <i>succeeded</i> ACH payment, through <i>requested</i> to <i>succeeded</i> or
 * <i>failed</i>, keyed {@code <refund id>:refund} at the PSP. A refund posts through the ledger only
 * when the PSP confirms it.
 */
class RefundTest extends OrchestratorTestBase {

    @Test
    void partialCardRefundsUpToTheCapturedAmountSucceedAndPostAndOneMoreCentIsRejected() {
        Merchant merchant = newMerchant("new");
        String paymentId = capturedCardPayment(merchant, 10_000, "card_ok");

        Http.Response first = refund(merchant, paymentId, UUID.randomUUID().toString(), 3_000);
        Http.Response second = refund(merchant, paymentId, UUID.randomUUID().toString(), 7_000);

        assertThat(first.status()).as(first.text()).isEqualTo(201);
        assertThat(first.string("state")).isEqualTo("succeeded");
        assertThat(first.number("amount")).isEqualTo(3_000);
        assertThat(first.string("paymentId")).isEqualTo(paymentId);
        assertThat(second.status()).as(second.text()).isEqualTo(201);
        assertThat(second.string("state")).isEqualTo("succeeded");
        assertThat(getRefund(merchant, paymentId, first.string("id")).text()).isEqualTo(first.text());

        String key = UUID.randomUUID().toString();
        Http.Response oneCentMore = refund(merchant, paymentId, key, 1);

        assertThat(oneCentMore.status()).as(oneCentMore.text()).isEqualTo(409);
        assertThat(oneCentMore.string("error")).isEqualTo("payment_not_refundable");
        assertThat(oneCentMore.string("reason")).isEqualTo("refund_exceeds_captured");
        assertThat(refund(merchant, paymentId, key, 1).text()).isEqualTo(oneCentMore.text());

        List<JsonNode> entries = ledgerEvents(merchant.id()).stream().map(e -> e.payload()).toList();
        assertThat(entries).extracting(e -> e.path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE", "REFUND", "REFUND");
        assertThat(entries.get(2).path("business_key").asString()).isEqualTo("refund:" + first.string("id"));
        assertThat(lines(entries.get(2))).contains("CREDIT PSP_CLEARING psp-a 3000");
        assertThat(getPayment(merchant, paymentId).number("amounts", "refunded")).isEqualTo(10_000);
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("captured");
        assertThat(paymentEvents(paymentId))
                .filteredOn(e -> e.type().equals("refund.updated"))
                .extracting(e -> e.payload().path("refund_id").asString() + " " + e.payload().path("state").asString())
                .containsExactly(
                        first.string("id") + " requested",
                        first.string("id") + " succeeded",
                        second.string("id") + " requested",
                        second.string("id") + " succeeded");
    }

    /**
     * An ACH refund is for the full amount and once only. The PSP accepts it, and it stays
     * <i>requested</i> until its success follows, two business days later; only then does it post.
     */
    @Test
    void anAchRefundIsFullAndOnceOnlyAndPostsWhenItSucceeds() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId = succeededAchPayment(merchant, 30_000, "bank_ok");

        Http.Response partial = refund(merchant, paymentId, UUID.randomUUID().toString(), 10_000);
        Http.Response full = refund(merchant, paymentId, UUID.randomUUID().toString(), 30_000);
        Http.Response again = refund(merchant, paymentId, UUID.randomUUID().toString(), 30_000);

        assertThat(partial.status()).as(partial.text()).isEqualTo(409);
        assertThat(partial.string("reason")).isEqualTo("partial_refund_not_supported");
        assertThat(full.status()).as(full.text()).isEqualTo(202);
        assertThat(full.string("state")).isEqualTo("requested");
        assertThat(again.status()).as(again.text()).isEqualTo(409);
        assertThat(again.string("error")).isEqualTo("payment_not_refundable");
        assertThat(again.string("reason")).isEqualTo("already_refunded");
        assertThat(ledgerKinds(merchant)).containsExactly("CAPTURE");

        // Requested on the Thursday, it succeeds two business days later: the Monday.
        advanceClock("P3D");
        assertThat(getRefund(merchant, paymentId, full.string("id")).string("state")).isEqualTo("requested");
        advanceClock("P1D");

        assertThat(getRefund(merchant, paymentId, full.string("id")).string("state")).isEqualTo("succeeded");
        assertThat(ledgerKinds(merchant)).containsExactly("CAPTURE", "REFUND");
        Http.Response afterwards = refund(merchant, paymentId, UUID.randomUUID().toString(), 30_000);
        assertThat(afterwards.status()).as(afterwards.text()).isEqualTo(409);
        assertThat(afterwards.string("reason")).isEqualTo("already_refunded");
        assertThat(ledgerKinds(merchant)).containsExactly("CAPTURE", "REFUND");
    }

    /** A refund from any state but <i>captured</i> (card) or <i>succeeded</i> (ACH) is rejected. */
    @Test
    void aRefundOfAPaymentNotYetCapturedOrSucceededIsRejectedAndChangesNothing() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        Http.Response processing =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(20_000, "bank_ok"));
        assertThat(processing.string("state")).isEqualTo("processing");
        String paymentId = processing.string("id");
        int events = paymentEvents(paymentId).size();
        String key = UUID.randomUUID().toString();

        Http.Response rejected = refund(merchant, paymentId, key, 20_000);

        assertThat(rejected.status()).as(rejected.text()).isEqualTo(409);
        assertThat(rejected.string("error")).isEqualTo("payment_not_refundable");
        assertThat(rejected.string("reason")).isEqualTo("processing");
        assertThat(paymentEvents(paymentId)).hasSize(events);
        assertThat(refund(merchant, paymentId, key, 20_000).text()).isEqualTo(rejected.text());
        String attemptId = processing.at("attempts").get(0).path("id").asString();
        assertThat(pspCalls.calls(attemptId)).extracting(PspCallLog.Call::operation).doesNotContain("refund");
        // Another merchant's payment is not found, and its key saves nothing.
        Merchant other = newMerchant("new");
        assertThat(refund(other, paymentId, key, 20_000).status()).isEqualTo(404);
        assertThat(getRefund(other, paymentId, UUID.randomUUID().toString()).status()).isEqualTo(404);
    }

    @Test
    void aRefundNeedsAPositiveAmountAndAnIdempotencyKey() {
        Merchant merchant = newMerchant("new");
        String paymentId = capturedCardPayment(merchant, 5_000, "card_ok");

        Http.Response noAmount =
                http().post("/payments/" + paymentId + "/refunds", merchant.auth(UUID.randomUUID().toString()), "{}");
        Http.Response noKey = http().post("/payments/" + paymentId + "/refunds", merchant.auth(), "{\"amount\":100}");

        assertThat(noAmount.status()).isEqualTo(400);
        assertThat(noAmount.string("reason")).isEqualTo("amount_must_be_positive_cents");
        assertThat(refund(merchant, paymentId, UUID.randomUUID().toString(), 0).status()).isEqualTo(400);
        assertThat(noKey.status()).isEqualTo(400);
        assertThat(noKey.string("reason")).isEqualTo("idempotency_key_required");
        assertThat(ledgerKinds(merchant)).containsExactly("AUTHORIZATION", "CAPTURE");
    }

    /**
     * A refund that fails after it succeeded moves to <i>failed</i>, posts nothing, so the refund
     * the ledger recorded stands, and raises a reconciliation break.
     */
    @Test
    void aRefundThatFailsAfterItSucceededRaisesABreakAndPostsNothing() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId = succeededAchPayment(merchant, 40_000, "bank_refund_failed_after_success");
        String refundId = refund(merchant, paymentId, UUID.randomUUID().toString(), 40_000).string("id");
        advanceClock("P4D");
        assertThat(getRefund(merchant, paymentId, refundId).string("state")).isEqualTo("succeeded");
        assertThat(ledgerKinds(merchant)).containsExactly("CAPTURE", "REFUND");

        advanceClock("P2D");

        assertThat(getRefund(merchant, paymentId, refundId).string("state")).isEqualTo("failed");
        assertThat(ledgerKinds(merchant)).containsExactly("CAPTURE", "REFUND");
        List<JsonNode> breaks = breakEvents(paymentId).stream().map(e -> e.payload()).toList();
        assertThat(breaks).hasSize(1);
        assertThat(breaks.get(0).path("kind").asString()).isEqualTo("refund_failed_after_success");
        assertThat(breaks.get(0).path("refund_id").asString()).isEqualTo(refundId);
        assertThat(breaks.get(0).path("fact_type").asString()).isEqualTo("refund_failed");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("succeeded");
        assertThat(getPayment(merchant, paymentId).number("amounts", "refunded")).isZero();
        // It stays posted, so the payment can't be refunded again.
        Http.Response again = refund(merchant, paymentId, UUID.randomUUID().toString(), 40_000);
        assertThat(again.string("reason")).isEqualTo("already_refunded");

        // The PSP took that refund back from the payer, so a return now doesn't pay the payer twice.
        String attemptId = getPayment(merchant, paymentId).at("attempts").get(0).path("id").asString();
        assertThat(postSigned(returnOf(attemptId)).status()).isEqualTo(200);
        awaitState(merchant, paymentId, "returned");
        assertThat(ledgerKinds(merchant)).containsExactly("CAPTURE", "REFUND", "PAYER_ACH_RETURN");
        assertThat(breakEvents(paymentId)).extracting(e -> e.payload().path("kind").asString())
                .containsExactly("refund_failed_after_success");
    }

    /**
     * A payer ACH return of a payment already refunded in full still posts, and raises a
     * reconciliation break: the payer was paid twice.
     */
    @Test
    void anAchReturnAfterAFullRefundPostsAndRaisesABreak() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId = succeededAchPayment(merchant, 50_000, "bank_ok");
        String attemptId = getPayment(merchant, paymentId).at("attempts").get(0).path("id").asString();
        String refundId = refund(merchant, paymentId, UUID.randomUUID().toString(), 50_000).string("id");
        advanceClock("P4D");
        assertThat(getRefund(merchant, paymentId, refundId).string("state")).isEqualTo("succeeded");

        assertThat(postSigned(returnOf(attemptId)).status()).isEqualTo(200);

        awaitState(merchant, paymentId, "returned");
        await(() -> breakEvents(paymentId), breaks -> breaks.size() == 1, "the break raised");
        assertThat(ledgerKinds(merchant)).containsExactly("CAPTURE", "REFUND", "PAYER_ACH_RETURN");
        JsonNode raised = breakEvents(paymentId).get(0).payload();
        assertThat(raised.path("kind").asString()).isEqualTo("payer_paid_twice");
        assertThat(raised.path("refund_id").asString()).isEqualTo(refundId);
        assertThat(raised.path("fact_type").asString()).isEqualTo("return");
    }

    /**
     * The other order, as the PSP runs it: the debit is returned while its full refund is still
     * pending, and the refund then succeeds. Both post, and the refund's success raises the break.
     */
    @Test
    void aFullRefundThatSucceedsAfterAnAchReturnPostsAndRaisesABreak() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId = succeededAchPayment(merchant, 60_000, "bank_returned_r01");
        String refundId = refund(merchant, paymentId, UUID.randomUUID().toString(), 60_000).string("id");

        // Returned on the Friday; the refund succeeds on the Monday.
        advanceClock("P4D");

        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("returned");
        assertThat(getRefund(merchant, paymentId, refundId).string("state")).isEqualTo("succeeded");
        assertThat(ledgerKinds(merchant)).containsExactly("CAPTURE", "PAYER_ACH_RETURN", "REFUND");
        List<JsonNode> breaks = breakEvents(paymentId).stream().map(e -> e.payload()).toList();
        assertThat(breaks).extracting(b -> b.path("kind").asString()).containsExactly("payer_paid_twice");
        assertThat(breaks.get(0).path("fact_type").asString()).isEqualTo("refund_succeeded");
    }

    /**
     * Failure-mode row 37: the PSP refunds, then the answer times out. The request commits
     * <i>refund unknown</i> and replies 202 with it, saved and replayed; the PSP's fact resolves
     * it, with exactly one refund entry. PSP A holds the fact (its chaos profile) until the clock
     * moves, so the webhook can't win the race with the request.
     */
    @Test
    void aRefundTimeoutResolvesWithExactlyOneRefundEntry() {
        Merchant merchant = newMerchant("new");
        String paymentId = capturedCardPayment(merchant, 12_000, "card_timeout_after_refund");
        String key = UUID.randomUUID().toString();
        Http.Response unknown;
        try {
            Simulators.PSP_A.admin().chaos("{\"seed\":1,\"outOfOrderWebhookRate\":1.0}");
            unknown = refund(merchant, paymentId, key, 12_000);

            assertThat(unknown.status()).as(unknown.text()).isEqualTo(202);
            assertThat(unknown.string("state")).isEqualTo("refund_unknown");
            assertThat(refund(merchant, paymentId, key, 12_000).text()).isEqualTo(unknown.text());
            assertThat(ledgerKinds(merchant)).containsExactly("AUTHORIZATION", "CAPTURE");

            // The held refund succeeded fact goes out with the next clock move.
            advanceClock("PT1M");
        } finally {
            Simulators.PSP_A.admin().clearChaos();
        }

        String refundId = unknown.string("id");
        await(
                () -> getRefund(merchant, paymentId, refundId).string("state"),
                "succeeded"::equals,
                "refund " + refundId + " succeeded");
        assertThat(ledgerKinds(merchant)).containsExactly("AUTHORIZATION", "CAPTURE", "REFUND");
        String attemptId = getPayment(merchant, paymentId).at("attempts").get(0).path("id").asString();
        assertThat(pspCalls.calls(attemptId))
                .filteredOn(c -> c.operation().equals("refund"))
                .extracting(PspCallLog.Call::pspKey)
                .containsExactly(refundId + ":refund");
        assertThat(paymentEvents(paymentId))
                .filteredOn(e -> e.type().equals("refund.updated"))
                .extracting(e -> e.payload().path("state").asString())
                .containsExactly("requested", "refund_unknown", "succeeded");
    }

    /**
     * N parallel refund requests with one key give one refund record, one PSP refund and one
     * refund entry. A slow PSP keeps the first request in flight while the others arrive.
     */
    @Test
    void parallelRefundsWithOneKeyGiveOneRefundOnePspRefundAndOneRefundEntry() throws Exception {
        Merchant merchant = newMerchant("new");
        String paymentId = capturedCardPayment(merchant, 25_000, "card_ok");
        String attemptId = getPayment(merchant, paymentId).at("attempts").get(0).path("id").asString();
        pspCalls.afterCall(
                call -> call.operation().equals("refund") && call.attemptId().equals(attemptId),
                call -> sleep(300));
        String key = UUID.randomUUID().toString();
        int requests = 8;

        List<Http.Response> responses = new ArrayList<>();
        CyclicBarrier start = new CyclicBarrier(requests);
        try (ExecutorService threads = Executors.newFixedThreadPool(requests)) {
            List<Future<Http.Response>> sent = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                sent.add(
                        threads.submit(
                                () -> {
                                    start.await(10, TimeUnit.SECONDS);
                                    return refund(merchant, paymentId, key, 25_000);
                                }));
            }
            for (Future<Http.Response> response : sent) {
                responses.add(response.get(30, TimeUnit.SECONDS));
            }
        }

        List<Http.Response> created = responses.stream().filter(r -> r.status() == 201).toList();
        List<Http.Response> inProgress = responses.stream().filter(r -> r.status() == 409).toList();
        assertThat(created).isNotEmpty().extracting(Http.Response::text).containsOnly(created.getFirst().text());
        assertThat(created.size() + inProgress.size()).isEqualTo(requests);
        assertThat(inProgress).isNotEmpty().allSatisfy(r -> assertThat(r.string("error")).isEqualTo("request_in_progress"));
        String refundId = created.getFirst().string("id");
        assertThat(created.getFirst().string("state")).isEqualTo("succeeded");
        assertThat(pspCalls.calls(attemptId))
                .filteredOn(c -> c.operation().equals("refund"))
                .extracting(PspCallLog.Call::pspKey)
                .containsExactly(refundId + ":refund");
        assertThat(ledgerKinds(merchant)).containsExactly("AUTHORIZATION", "CAPTURE", "REFUND");
        assertThat(paymentEvents(paymentId))
                .filteredOn(e -> e.type().equals("refund.updated"))
                .extracting(e -> e.payload().path("refund_id").asString())
                .containsOnly(refundId);
        assertThat(refund(merchant, paymentId, key, 25_000).text()).isEqualTo(created.getFirst().text());
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * A payer ACH return of the attempt's debit, as the PSP would report it, under a new event id:
     * its <i>debit succeeded</i> fact, retyped. Waits until the attempt's facts have all arrived.
     */
    private String returnOf(String attemptId) {
        awaitInboxSettled(Simulators.PSP_A, attemptId);
        String debitSucceeded =
                Simulators.PSP_A.admin().facts(attemptId).stream()
                        .filter(f -> f.path("type").asString().equals("debit_succeeded"))
                        .findFirst()
                        .orElseThrow()
                        .toString();
        return debitSucceeded
                .replaceFirst("\"eventId\":\"[^\"]*\"", "\"eventId\":\"evt_return_" + UUID.randomUUID() + "\"")
                .replace(
                        "\"type\":\"debit_succeeded\"",
                        "\"type\":\"return\",\"pspCode\":\"R01\",\"returnCategory\":\"insufficient_funds\"");
    }

    private Http.Response postSigned(String fact) {
        return postWebhook("psp-a", fact, signature(Simulators.secret("psp-a"), Instant.now(), fact));
    }

    /** A succeeded ACH payment's id; the clock stands on a Monday. */
    String succeededAchPayment(Merchant merchant, long amount, String bankAccountToken) {
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(amount, bankAccountToken))
                        .string("id");
        advanceClock("P3D");
        awaitState(merchant, paymentId, "succeeded");
        return paymentId;
    }

    List<String> ledgerKinds(Merchant merchant) {
        return ledgerEvents(merchant.id()).stream().map(e -> e.payload().path("kind").asString()).toList();
    }

    /** A captured card payment's id. */
    String capturedCardPayment(Merchant merchant, long amount, String cardToken) {
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(amount, cardToken)).string("id");
        awaitState(merchant, paymentId, "captured");
        return paymentId;
    }
}
