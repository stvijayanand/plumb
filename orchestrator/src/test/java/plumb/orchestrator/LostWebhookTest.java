package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * Lost webhook-only PSP facts (#119, design doc section 11, rows 30 and 32): some facts reach the
 * orchestrator only by webhook (an ACH debit's success, failure or return, an authorization's
 * expiry, the PSP giving up on step-up, a step-up's <i>authorized</i>, an ACH refund's success or
 * later failure). PSP A drops every webhook in these tests, so each payment or refund waits where
 * it is until it has waited on such a fact past its threshold on the simulated clock; then the
 * sweeper queries the PSP and applies the facts it answers through the apply-PSP-fact function,
 * with the ledger entries they imply.
 *
 * <p>The thresholds are the defaults: 3 business days for an ACH debit processing or succeeded and
 * an ACH refund requested or succeeded, the PSP's authorization expiry plus 1 hour for a card
 * authorized or in review, and 30 minutes for a card awaiting step-up.
 *
 * <p>A clock step waits {@code fact-patience} for the facts the PSP reports emitting; every one is
 * dropped here, so it is short. The idempotency lock is 2 s and the PSP timeout 1 s, as in {@link
 * SweeperTest}, so the sweeper takes up an unknown outcome in seconds. The context is its own,
 * closed after the class.
 */
@DirtiesContext
@TestPropertySource(
        properties = {
            "plumb.orchestrator.clock.fact-patience=200ms",
            "plumb.orchestrator.idempotency.lock-duration=2s",
            "plumb.orchestrator.psp-timeout=1s",
            "plumb.orchestrator.sweeper.interval=100ms"
        })
class LostWebhookTest extends OrchestratorTestBase {

    @Autowired Sweeper sweeper;
    @Autowired CaptureWorker captureWorker;

    @AfterEach
    void clearChaos() {
        Simulators.PSP_A.admin().clearChaos();
        sweeper.resume();
        captureWorker.resume();
    }

    private static void dropWebhooks() {
        Simulators.PSP_A.admin().chaos("{\"seed\":1,\"dropWebhookRate\":1.0}");
    }

    @Test
    void anAchDebitsLostSuccessIsQueriedOnceProcessingHasLastedThreeBusinessDays() {
        clockToAMonday();
        dropWebhooks();
        Merchant merchant = newMerchant("established");
        Payment payment = create(merchant, achPayment(20_000, "bank_ok"));
        assertThat(payment.state()).isEqualTo("processing");

        advanceClock("P2DT23H");
        assertThat(state(merchant, payment)).as("succeeded at the PSP on Wednesday, its webhook lost")
                .isEqualTo("processing");

        advanceClock("PT1H");

        assertThat(state(merchant, payment)).isEqualTo("succeeded");
        assertThat(ledgerKinds(merchant)).containsExactly("CAPTURE");
        assertThat(Simulators.PSP_A.admin().deliveries(payment.attemptId()).values()).containsOnly("dropped");
    }

    @Test
    void anAchDebitsLostFailureEndsFailedWithNothingPosted() {
        clockToAMonday();
        dropWebhooks();
        Merchant merchant = newMerchant("established");
        Payment payment = create(merchant, achPayment(20_000, "bank_debit_failed_r02"));

        advanceClock("P3D");

        assertThat(state(merchant, payment)).isEqualTo("failed");
        assertThat(ledgerKinds(merchant)).isEmpty();
    }

    /**
     * The wait counts from the PSP's success, not from when Plumb learned of it (#134): the
     * success's webhook lost, Plumb learns of it a day late, from the processing query.
     */
    @Test
    void anAchDebitsLostReturnIsQueriedThreeBusinessDaysAfterThePspSucceeded() {
        clockToAMonday();
        dropWebhooks();
        Merchant merchant = newMerchant("established");
        Payment payment = create(merchant, achPayment(20_000, "bank_returned_r01"));
        advanceClock("P3D");
        assertThat(state(merchant, payment)).isEqualTo("succeeded");

        // Succeeded at the PSP Wednesday, here Thursday; returned at the PSP Friday, its webhook
        // lost; queried Monday, three business days after the PSP's success.
        advanceClock("P3DT23H");
        assertThat(state(merchant, payment)).isEqualTo("succeeded");
        advanceClock("PT1H");

        assertThat(state(merchant, payment)).isEqualTo("returned");
        assertThat(ledgerKinds(merchant)).containsExactly("CAPTURE", "PAYER_ACH_RETURN");
    }

    @Test
    void aCardsLostExpiryIsQueriedAnHourAfterTheAuthorizationExpiryAndItsPendingEntryCloses() {
        dropWebhooks();
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));
        Payment payment = create(merchant, cardPayment(30_000, "card_ok"));
        assertThat(payment.state()).isEqualTo("in_review");

        advanceClock("P7DT59M");
        assertThat(state(merchant, payment)).isEqualTo("in_review");
        advanceClock("PT1M");

        assertThat(state(merchant, payment)).isEqualTo("expired");
        // The expiry posts nothing; the ledger's expiry job closes the pending entry past its grace.
        advanceClock("PT1M");
        assertThat(ledgerKinds(merchant)).containsExactly("AUTHORIZATION", "VOID");
    }

    /**
     * The wait counts from the PSP's authorization, not from when the payment last entered
     * <i>authorized</i>: approved after three days in review, with the capture worker down, the
     * card is still queried an hour after the PSP let the authorization lapse.
     */
    @Test
    void aCardApprovedOutOfReviewIsQueriedAnHourAfterItsAuthorizationExpiresNotAfterTheApproval() {
        captureWorker.pause();
        dropWebhooks();
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));
        Payment payment = create(merchant, cardPayment(30_000, "card_ok"));
        advanceClock("P3D");
        Http.Response approved = http().post(
                "/admin/payments/" + payment.id() + "/review-decision",
                java.util.Map.of("Idempotency-Key", UUID.randomUUID().toString()),
                "{\"decision\":\"approve\"}");
        assertThat(approved.string("state")).as(approved.text()).isEqualTo("authorized");

        advanceClock("P4DT1H");

        assertThat(state(merchant, payment)).isEqualTo("expired");
    }

    @Test
    void aStepUpThePspGaveUpOnIsQueriedAfterThirtyMinutesAndEndsFailed() {
        dropWebhooks();
        Merchant merchant = newMerchant("new");
        Payment payment = stepUpPayment(merchant);

        advanceClock("PT29M");
        assertThat(state(merchant, payment)).as("given up at the PSP after 15 minutes, its webhook lost")
                .isEqualTo("awaiting_step_up");
        advanceClock("PT1M");

        Http.Response failed = getPayment(merchant, payment.id());
        assertThat(failed.string("state")).isEqualTo("failed");
        assertThat(failed.at("attempts").get(0).path("counted").asBoolean()).isTrue();
        assertThat(ledgerKinds(merchant)).isEmpty();
    }

    @Test
    void aPassedStepUpsLostAuthorizationIsQueriedAfterThirtyMinutesAndTheCardIsCaptured() {
        dropWebhooks();
        Merchant merchant = newMerchant("new");
        Payment payment = stepUpPayment(merchant);
        Http.Response passed = Simulators.PSP_A.admin().stepUp(payment.attemptId(), "passed");
        assertThat(passed.status()).as(passed.text()).isEqualTo(200);

        advanceClock("PT30M");

        awaitState(merchant, payment.id(), "captured");
        assertThat(ledgerKinds(merchant)).containsExactly("AUTHORIZATION", "CAPTURE");
    }

    @Test
    void anAchRefundsLostSuccessIsQueriedOnceItHasWaitedThreeBusinessDays() {
        clockToAMonday();
        Merchant merchant = newMerchant("established");
        Payment payment = create(merchant, achPayment(20_000, "bank_ok"));
        advanceClock("P3D");
        assertThat(state(merchant, payment)).isEqualTo("succeeded");
        dropWebhooks();
        Http.Response requested = refund(merchant, payment.id(), UUID.randomUUID().toString(), 20_000);
        assertThat(requested.string("state")).as(requested.text()).isEqualTo("requested");
        String refundId = requested.string("id");

        // Requested Thursday; succeeded at the PSP Monday, its webhook lost; queried Tuesday.
        advanceClock("P4DT23H");
        assertThat(getRefund(merchant, payment.id(), refundId).string("state")).isEqualTo("requested");
        advanceClock("PT1H");

        assertThat(getRefund(merchant, payment.id(), refundId).string("state")).isEqualTo("succeeded");
        assertThat(ledgerKinds(merchant)).containsExactly("CAPTURE", "REFUND");
    }

    /**
     * The wait counts from the PSP's success, not from when Plumb learned of it (#134): the
     * success's webhook lost, Plumb learns of it a day late, from the requested query.
     */
    @Test
    void anAchRefundsLostFailureAfterItSucceededIsQueriedAndRaisesABreak() {
        clockToAMonday();
        Merchant merchant = newMerchant("established");
        Payment payment = create(merchant, achPayment(20_000, "bank_refund_failed_after_success"));
        advanceClock("P3D");
        dropWebhooks();
        String refundId = refund(merchant, payment.id(), UUID.randomUUID().toString(), 20_000).string("id");
        advanceClock("P5D");
        assertThat(getRefund(merchant, payment.id(), refundId).string("state")).isEqualTo("succeeded");

        // Succeeded at the PSP Monday, here Tuesday; failed at the PSP Wednesday, its webhook
        // lost; queried Thursday, three business days after the PSP's success.
        advanceClock("P1DT23H");
        assertThat(getRefund(merchant, payment.id(), refundId).string("state")).isEqualTo("succeeded");
        advanceClock("PT1H");

        assertThat(getRefund(merchant, payment.id(), refundId).string("state")).isEqualTo("failed");
        assertThat(ledgerKinds(merchant)).containsExactly("CAPTURE", "REFUND");
        assertThat(breakEvents(payment.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("refund_failed_after_success");
    }

    /**
     * Found by the property test: a void whose outcome is unknown, and the authorization expires,
     * its webhook lost. The sweeper's status query answers the <i>expired</i> fact, which it
     * applies, instead of resending the void, which the PSP would reject.
     */
    @Test
    void aLostExpiryWhileAVoidsOutcomeIsUnknownIsAppliedFromTheSweepersQuery() {
        dropWebhooks();
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));
        Payment payment = create(merchant, cardPayment(30_000, "card_5xx_without_effect_on_void"));
        sweeper.pause();
        Http.Response voided = http().post(
                "/payments/" + payment.id() + "/void", merchant.auth(UUID.randomUUID().toString()), "{}");
        assertThat(voided.string("state")).as(voided.text()).isEqualTo("void_unknown");
        advanceClock("P8D");

        sweeper.resume();

        awaitState(merchant, payment.id(), "expired");
        assertThat(breakEvents(payment.id())).isEmpty();
        assertThat(ledgerKinds(merchant)).containsExactly("AUTHORIZATION", "VOID");
    }

    /**
     * Found by the property test: an ACH debit fails at the PSP, its webhook lost, and the merchant
     * cancels it before the processing wait is up. The PSP rejects the cancel, the debit having
     * failed; the sweeper's resend gets the same answer, so it queries the PSP and applies the
     * <i>debit failed</i> fact instead of raising a break.
     */
    @Test
    void aCancelRejectedBecauseTheDebitFailedItsWebhookLostEndsFailedWithoutABreak() {
        clockToAMonday();
        dropWebhooks();
        Merchant merchant = newMerchant("established");
        Payment payment = create(merchant, achPayment(20_000, "bank_debit_failed_r02"));
        advanceClock("P1D");
        assertThat(state(merchant, payment)).as("failed at the PSP on Tuesday, its webhook lost")
                .isEqualTo("processing");

        Http.Response canceled = http().post(
                "/payments/" + payment.id() + "/cancel", merchant.auth(UUID.randomUUID().toString()), "{}");
        assertThat(canceled.string("state")).as(canceled.text()).isEqualTo("canceling");

        awaitState(merchant, payment.id(), "failed");
        assertThat(breakEvents(payment.id())).isEmpty();
        assertThat(ledgerKinds(merchant)).isEmpty();
    }

    /** A payment as created: its id, its first attempt's id and its state. */
    record Payment(String id, String attemptId, String state) {}

    private Payment create(Merchant merchant, String body) {
        Http.Response created = createPayment(merchant, UUID.randomUUID().toString(), body);
        assertThat(created.status()).as(created.text()).isIn(201, 202);
        return new Payment(
                created.string("id"), created.at("attempts").get(0).path("id").asString(), created.string("state"));
    }

    private Payment stepUpPayment(Merchant merchant) {
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.STEP_UP));
        Payment payment = create(merchant, cardPayment(32_000, "card_ok"));
        assertThat(payment.state()).isEqualTo("awaiting_step_up");
        return payment;
    }

    private String state(Merchant merchant, Payment payment) {
        return getPayment(merchant, payment.id()).string("state");
    }

    private List<String> ledgerKinds(Merchant merchant) {
        return ledgerEvents(merchant.id()).stream().map(e -> e.payload().path("kind").asString()).toList();
    }
}
