package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import plumb.outbox.OutboxEvent;

/**
 * The sweeper (#101): it resumes every payment stuck longer than the idempotency lock without
 * waiting for the client. Where a PSP call's outcome is unknown it queries the PSP, and resends with
 * the same PSP key, which the PSP answers with what it did the first time.
 *
 * <p>The lock is 2 s here instead of 30 s, so the test needn't wait, and the sweeper runs often.
 * The PSP timeout is 1 s, so the lock outlasts it as ADR 0007 asks: the sweeper never takes a
 * payment over from a request still waiting on its PSP call. PSP
 * A drops every webhook in these tests (its chaos profile), so only the sweeper can resolve a
 * payment. The context is its own, closed after the class, like {@link LockExpiryTest}'s.
 */
@DirtiesContext
@TestPropertySource(
        properties = {
            "plumb.orchestrator.idempotency.lock-duration=2s",
            "plumb.orchestrator.psp-timeout=1s",
            "plumb.orchestrator.sweeper.interval=100ms"
        })
class SweeperTest extends OrchestratorTestBase {

    @Autowired CaptureWorker captureWorker;

    @AfterEach
    void clearChaos() {
        Simulators.PSP_A.admin().clearChaos();
    }

    private static void dropWebhooks() {
        Simulators.PSP_A.admin().chaos("{\"seed\":1,\"dropWebhookRate\":1.0}");
    }

    @Test
    void theSweepersQueryResolvesAnAuthorizationUnknownWithOnePendingEntry() {
        dropWebhooks();
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(
                        merchant, UUID.randomUUID().toString(), cardPayment(15_000, "card_timeout_after_authorize"));
        assertThat(created.status()).as(created.text()).isEqualTo(202);
        assertThat(created.string("state")).isEqualTo("authorization_unknown");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        awaitState(merchant, created.string("id"), "captured");

        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE");
        // The resend got the PSP's first answer again: it authorized once.
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "captured");
        assertThat(paymentEvents(created.string("id")))
                .filteredOn(e -> e.type().equals("payment.updated"))
                .extracting(e -> e.payload().path("state").asString())
                .containsSubsequence("authorizing", "authorization_unknown", "authorized", "capturing", "captured");
    }

    /**
     * Failure-mode row 14: the orchestrator crashes after T2 committed <i>authorizing</i> and before
     * the authorize reached the PSP. The sweeper sends it, with the same PSP key.
     */
    @Test
    void aCrashBetweenT2AndThePspCallIsResumedByTheSweeperWithTheSamePspKey() {
        Merchant merchant = newMerchant("new");
        pspCalls.crashBefore(call -> call.operation().equals("authorize") && call.amount() == 31_337);
        String key = UUID.randomUUID().toString();
        String body = cardPayment(31_337, "card_ok");

        Http.Response crashed = createPayment(merchant, key, body);

        assertThat(crashed.status()).as(crashed.text()).isEqualTo(500);
        await(
                () -> ledgerEvents(merchant.id()).stream().map(e -> e.payload().path("kind").asString()).toList(),
                kinds -> kinds.equals(List.of("AUTHORIZATION", "CAPTURE")),
                "the sweeper to resume the payment, and the capture worker to capture it");
        // The client's replay finds the payment done, and saves that.
        Http.Response replay = createPayment(merchant, key, body);
        assertThat(replay.status()).as(replay.text()).isEqualTo(201);
        assertThat(replay.string("state")).isEqualTo("captured");
        assertThat(replay.at("attempts")).hasSize(1);
        String attemptId = replay.at("attempts").get(0).path("id").asString();
        assertThat(pspCalls.calls(attemptId))
                .filteredOn(c -> c.operation().equals("authorize"))
                .extracting(PspCallLog.Call::pspKey)
                .hasSizeGreaterThanOrEqualTo(2)
                .containsOnly(attemptId + ":authorize");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "captured");
    }

    /**
     * Failure-mode row 16, past the PSP timeout: the PSP keeps answering {@code NotExecutedRetry},
     * so the request gives up waiting and replies 202 with the payment in flight; the sweeper sends
     * the call again with the same PSP key once the PSP takes it.
     */
    @Test
    void aNotExecutedRetryPastThePspTimeoutLeavesThePaymentInFlightForTheSweeper() {
        Merchant merchant = newMerchant("new");
        pspCalls.fault(
                call -> call.operation().equals("authorize") && call.amount() == 41_414,
                call -> new PspResult.NotExecutedRetry(Duration.ofMillis(200)));

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(41_414, "card_ok"));

        assertThat(created.status()).as(created.text()).isEqualTo(202);
        assertThat(created.string("state")).isEqualTo("authorizing");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        assertThat(pspCalls.calls(attemptId)).hasSizeGreaterThan(1);
        pspCalls.clearFaults();

        awaitState(merchant, created.string("id"), "captured");
        assertThat(pspCalls.calls(attemptId))
                .filteredOn(c -> c.operation().equals("authorize"))
                .extracting(PspCallLog.Call::pspKey)
                .containsOnly(attemptId + ":authorize");
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE");
    }

    /**
     * Failure-mode row 11: the request never gets past its risk call (here it hangs, as if its
     * process had died), leaving the payment in <i>created</i> with no risk outcome. The sweeper
     * asks the risk service again with the same attempt id and carries the payment on.
     */
    @Test
    void aPaymentStuckInCreatedIsResumedByAskingRiskAgainWithTheSameAttemptId() throws Exception {
        Merchant merchant = newMerchant("new");
        CountDownLatch inRisk = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        risk.script(
                merchant.id(),
                request -> {
                    if (calls.incrementAndGet() == 1) {
                        inRisk.countDown();
                        IdempotencyTest.awaitLatch(release);
                    }
                    return Optional.of(RiskDecision.APPROVE);
                });
        String key = UUID.randomUUID().toString();
        String body = cardPayment(23_000, "card_ok");
        CompletableFuture<Http.Response> stuck =
                CompletableFuture.supplyAsync(() -> createPayment(merchant, key, body));
        assertThat(inRisk.await(10, TimeUnit.SECONDS)).isTrue();

        await(
                () -> ledgerEvents(merchant.id()).stream().map(e -> e.payload().path("kind").asString()).toList(),
                kinds -> kinds.equals(List.of("AUTHORIZATION", "CAPTURE")),
                "the sweeper to resume the payment");
        release.countDown();

        Http.Response answered = stuck.get(20, TimeUnit.SECONDS);
        assertThat(answered.status()).as(answered.text()).isEqualTo(201);
        assertThat(answered.string("state")).isEqualTo("captured");
        String attemptId = answered.at("attempts").get(0).path("id").asString();
        assertThat(risk.requests(merchant.id()))
                .extracting(r -> r.attemptId().toString())
                .containsExactly(attemptId, attemptId);
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "captured");
    }

    /** The game day (failure-mode row 25): the PSP times out after capturing. */
    @Test
    void aCaptureTimeoutAfterThePspCapturedPostsExactlyOneCapture() {
        dropWebhooks();
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(
                        merchant, UUID.randomUUID().toString(), cardPayment(26_000, "card_timeout_after_capture"));
        assertThat(created.status()).as(created.text()).isEqualTo(201);
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        awaitState(merchant, paymentId, "captured");

        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "captured");
        assertThat(paymentEvents(paymentId))
                .filteredOn(e -> e.type().equals("payment.updated"))
                .extracting(e -> e.payload().path("state").asString())
                .containsSubsequence("capturing", "capture_unknown", "captured");
    }

    /** Failure-mode row 37: a void with no answer that says what happened. */
    @Test
    void aVoidTimeoutLeavesVoidUnknownUntilTheSweeperResolvesIt() {
        dropWebhooks();
        Merchant merchant = newMerchant("new");
        captureWorker.pause();
        try {
            Http.Response created =
                    createPayment(merchant, UUID.randomUUID().toString(), cardPayment(17_000, "card_timeout_after_void"));
            assertThat(created.string("state")).isEqualTo("authorized");
            String paymentId = created.string("id");
            String key = UUID.randomUUID().toString();

            Http.Response voiding =
                    http().post("/payments/" + paymentId + "/void", merchant.auth(key), "");

            assertThat(voiding.status()).as(voiding.text()).isEqualTo(202);
            assertThat(voiding.string("state")).isEqualTo("void_unknown");
            awaitState(merchant, paymentId, "voided");
            assertThat(ledgerEvents(merchant.id()))
                    .extracting(e -> e.payload().path("kind").asString())
                    .containsExactly("AUTHORIZATION", "VOID");
            // The saved 202 is replayed.
            assertThat(http().post("/payments/" + paymentId + "/void", merchant.auth(key), "").text())
                    .isEqualTo(voiding.text());
        } finally {
            captureWorker.resume();
        }
    }

    /** Failure-mode rows 15 and 30 for ACH: a submit with no answer, and its webhook lost. */
    @Test
    void aSubmitTimeoutLeavesSubmitUnknownUntilTheSweeperResolvesIt() {
        dropWebhooks();
        Merchant merchant = newMerchant("new");

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(19_000, "bank_timeout_after_submit"));

        assertThat(created.status()).as(created.text()).isEqualTo(202);
        assertThat(created.string("state")).isEqualTo("submit_unknown");
        awaitState(merchant, created.string("id"), "processing");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("debit_processing");
    }

    /** An analyst's approval submits the ACH debit; the submit's outcome is unknown. */
    @Test
    void aSubmitTimeoutAfterAReviewApprovalIsResolvedByTheSweeper() {
        dropWebhooks();
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(21_000, "bank_timeout_after_submit"));
        assertThat(created.string("state")).isEqualTo("in_review");
        String paymentId = created.string("id");

        Http.Response approved =
                http().post(
                                "/admin/payments/" + paymentId + "/review-decision",
                                Map.of("Idempotency-Key", UUID.randomUUID().toString()),
                                "{\"decision\":\"approve\"}");

        assertThat(approved.status()).as(approved.text()).isEqualTo(202);
        assertThat(approved.string("state")).isEqualTo("submit_unknown");
        awaitState(merchant, paymentId, "processing");
    }

    /** Failure-mode row 37: an ACH cancel with no answer that says what happened. */
    @Test
    void aCancelTimeoutLeavesCancelUnknownUntilTheSweeperResolvesIt() {
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(22_000, "bank_timeout_after_cancel"));
        assertThat(created.string("state")).isEqualTo("processing");
        String paymentId = created.string("id");
        dropWebhooks();

        Http.Response canceling =
                http().post("/payments/" + paymentId + "/cancel", merchant.auth(UUID.randomUUID().toString()), "");

        assertThat(canceling.status()).as(canceling.text()).isEqualTo(202);
        assertThat(canceling.string("state")).isEqualTo("cancel_unknown");
        awaitState(merchant, paymentId, "canceled");
        assertThat(ledgerEvents(merchant.id())).isEmpty();
    }

    /**
     * A 5xx without effect: the authorize's outcome is unknown, but nothing ran. The sweeper's query
     * finds no record, moves the payment back to <i>authorizing</i>, and sends the authorize with
     * the same PSP key, which the PSP now executes for real.
     */
    @Test
    void aStatusQueryThatFindsNoRecordSendsTheCallAgainWithTheSameKey() {
        dropWebhooks();
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(
                        merchant,
                        UUID.randomUUID().toString(),
                        cardPayment(24_000, "card_5xx_without_effect_on_authorize"));
        assertThat(created.status()).as(created.text()).isEqualTo(202);
        assertThat(created.string("state")).isEqualTo("authorization_unknown");
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        awaitState(merchant, paymentId, "captured");

        assertThat(paymentEvents(paymentId))
                .filteredOn(e -> e.type().equals("payment.updated"))
                .extracting(e -> e.payload().path("state").asString())
                .containsSubsequence("authorization_unknown", "authorizing", "authorized", "captured");
        assertThat(pspCalls.calls(attemptId))
                .extracting(PspCallLog.Call::operation)
                .containsSubsequence("authorize", "query", "authorize");
        assertThat(pspCalls.calls(attemptId))
                .filteredOn(c -> c.operation().equals("authorize"))
                .extracting(PspCallLog.Call::pspKey)
                .containsOnly(attemptId + ":authorize");
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE");
    }

    /**
     * A resend the PSP rejects (here a cancel it refuses, its answer stored) would get the same
     * rejection however often it is sent. The sweeper raises one reconciliation break and stops
     * taking the payment up, so a person decides; it doesn't resend every lock's length forever.
     */
    @Test
    void aResendThePspRejectsRaisesOneBreakAndTheSweeperStops() throws Exception {
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(27_272, "bank_ok"));
        assertThat(created.string("state")).isEqualTo("processing");
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        pspCalls.fault(
                call -> call.operation().equals("cancel") && call.attemptId().equals(attemptId),
                call -> new PspResult.Rejected("debit_failed"));

        Http.Response canceling =
                http().post("/payments/" + paymentId + "/cancel", merchant.auth(UUID.randomUUID().toString()), "");
        assertThat(canceling.status()).as(canceling.text()).isEqualTo(202);
        assertThat(canceling.string("state")).isEqualTo("canceling");

        List<OutboxEvent> breaks = await(() -> breakEvents(paymentId), b -> !b.isEmpty(), "a break");
        assertThat(breaks).hasSize(1);
        assertThat(breaks.get(0).payload().path("kind").asString()).isEqualTo("resend_rejected");
        assertThat(breaks.get(0).payload().path("psp_answer").asString()).isEqualTo("debit_failed");
        long cancels = cancelCalls(attemptId);
        // Three more lock lengths: no more resends, and no second break.
        Thread.sleep(6_000);
        assertThat(cancelCalls(attemptId)).isEqualTo(cancels);
        assertThat(breakEvents(paymentId)).hasSize(1);
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("canceling");
    }

    /**
     * Failure-mode row 37: a refund whose outcome is unknown is resolved by the sweeper too. It
     * queries the PSP for the refund, which has it, and resends with the same PSP key, {@code
     * <refund id>:refund}: the PSP answers with what it did the first time, and the refund posts once.
     */
    @Test
    void theSweeperResolvesARefundUnknownWithOneRefundEntry() {
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(16_000, "card_timeout_after_refund"))
                        .string("id");
        awaitState(merchant, paymentId, "captured");
        dropWebhooks();

        Http.Response unknown = refund(merchant, paymentId, UUID.randomUUID().toString(), 16_000);

        assertThat(unknown.status()).as(unknown.text()).isEqualTo(202);
        assertThat(unknown.string("state")).isEqualTo("refund_unknown");
        String refundId = unknown.string("id");
        await(
                () -> getRefund(merchant, paymentId, refundId).string("state"),
                "succeeded"::equals,
                "the sweeper to resolve refund " + refundId);
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE", "REFUND");
        assertThat(pspCalls.calls(refundId)).extracting(PspCallLog.Call::operation).contains("query refund");
        String attemptId = getPayment(merchant, paymentId).at("attempts").get(0).path("id").asString();
        assertThat(pspCalls.calls(attemptId))
                .filteredOn(c -> c.operation().equals("refund"))
                .extracting(PspCallLog.Call::pspKey)
                .hasSizeGreaterThanOrEqualTo(2)
                .containsOnly(refundId + ":refund");
    }

    /**
     * A crash after T1 requested the refund and before its PSP call: the sweeper sends it, with
     * the same PSP key, and the refund posts once.
     */
    @Test
    void aRefundCrashedBeforeItsPspCallIsSentByTheSweeper() {
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(17_000, "card_ok")).string("id");
        awaitState(merchant, paymentId, "captured");
        String attemptId = getPayment(merchant, paymentId).at("attempts").get(0).path("id").asString();
        pspCalls.crashBefore(call -> call.operation().equals("refund") && call.attemptId().equals(attemptId));
        String key = UUID.randomUUID().toString();

        Http.Response crashed = refund(merchant, paymentId, key, 17_000);

        assertThat(crashed.status()).as(crashed.text()).isEqualTo(500);
        await(
                () -> ledgerEvents(merchant.id()).stream().map(e -> e.payload().path("kind").asString()).toList(),
                kinds -> kinds.equals(List.of("AUTHORIZATION", "CAPTURE", "REFUND")),
                "the sweeper to send the refund");
        // The client's replay finds the refund done, and saves that.
        Http.Response replay = refund(merchant, paymentId, key, 17_000);
        assertThat(replay.status()).as(replay.text()).isEqualTo(201);
        assertThat(replay.string("state")).isEqualTo("succeeded");
        assertThat(pspCalls.calls(attemptId))
                .filteredOn(c -> c.operation().equals("refund"))
                .extracting(PspCallLog.Call::pspKey)
                .containsOnly(replay.string("id") + ":refund");
    }

    private long cancelCalls(String attemptId) {
        return pspCalls.calls(attemptId).stream().filter(c -> c.operation().equals("cancel")).count();
    }
}
