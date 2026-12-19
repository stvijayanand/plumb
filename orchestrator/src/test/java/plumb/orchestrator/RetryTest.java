package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Attempts and automatic retries (#103, design doc section 6): a card soft decline and an ACH R01
 * move the payment to <i>retry scheduled</i>, and a due job on the simulated clock opens a new
 * attempt, scored afresh and with its own PSP keys, one business day later for a card and two for
 * ACH. A payment has up to 3 counted attempts.
 */
class RetryTest extends OrchestratorTestBase {

    @Test
    void aSoftDeclinedCardIsRetriedAfterOneBusinessDayAndCanSucceedOnTheNewAttempt() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        // The PSP soft-declines the first attempt's authorize only; the card is good after.
        softDeclineTheFirstAuthorize();

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(8_000, "card_ok"));

        assertThat(created.status()).as(created.text()).isEqualTo(202);
        assertThat(created.string("state")).isEqualTo("retry_scheduled");
        JsonNode first = created.at("attempts").get(0);
        assertThat(first.path("state").asString()).isEqualTo("failed");
        assertThat(first.path("counted").asBoolean()).isTrue();
        String paymentId = created.string("id");

        // Not yet: Monday 15:00 plus 23 hours.
        advanceClock("PT23H");
        Http.Response waiting = getPayment(merchant, paymentId);
        assertThat(waiting.string("state")).isEqualTo("retry_scheduled");
        assertThat(waiting.at("attempts").size()).isEqualTo(1);

        // Tuesday 15:00: one business day after the decline.
        advanceClock("PT1H");

        Http.Response captured = awaitState(merchant, paymentId, "captured");
        JsonNode attempts = captured.at("attempts");
        assertThat(attempts.size()).isEqualTo(2);
        JsonNode second = attempts.get(1);
        assertThat(second.path("number").asInt()).isEqualTo(2);
        assertThat(second.path("state").asString()).isEqualTo("captured");
        assertThat(second.path("riskOutcome").path("value").asString()).isEqualTo("approve");
        String secondId = second.path("id").asString();
        assertThat(pspCalls.calls(secondId))
                .extracting(PspCallLog.Call::pspKey)
                .containsExactly(secondId + ":authorize", secondId + ":capture");
        assertThat(captured.number("amounts", "captured")).isEqualTo(8_000);
    }

    /**
     * R01 (insufficient funds): the debit fails one business day after submit, and is reinitiated
     * two business days after that, on a new attempt with its own PSP keys.
     */
    @Test
    void anR01AchDebitIsReinitiatedAfterTwoBusinessDays() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(40_000, "bank_debit_failed_r01"))
                        .string("id");

        // Monday's debit fails Tuesday.
        advanceClock("P1D");

        Http.Response scheduled = getPayment(merchant, paymentId);
        assertThat(scheduled.string("state")).isEqualTo("retry_scheduled");
        assertThat(scheduled.at("attempts").size()).isEqualTo(1);
        assertThat(scheduled.at("attempts").get(0).path("state").asString()).isEqualTo("failed");

        // Not on Wednesday.
        advanceClock("P1D");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("retry_scheduled");

        // Thursday: two business days after the failure.
        advanceClock("P1D");

        Http.Response reinitiated = getPayment(merchant, paymentId);
        assertThat(reinitiated.string("state")).isEqualTo("processing");
        JsonNode attempts = reinitiated.at("attempts");
        assertThat(attempts.size()).isEqualTo(2);
        String secondId = attempts.get(1).path("id").asString();
        assertThat(attempts.get(1).path("state").asString()).isEqualTo("processing");
        assertThat(pspCalls.calls(secondId))
                .extracting(PspCallLog.Call::pspKey)
                .containsExactly(secondId + ":submit");
        assertThat(ledgerEvents(merchant.id())).isEmpty();
    }

    /** R02 (account closed) isn't retried: the payment fails. */
    @Test
    void anR02AchDebitFailsWithNoRetry() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(40_000, "bank_debit_failed_r02"))
                        .string("id");

        advanceClock("P5D");

        Http.Response failed = getPayment(merchant, paymentId);
        assertThat(failed.string("state")).isEqualTo("failed");
        assertThat(failed.at("attempts").size()).isEqualTo(1);
    }

    /** An advance past a retry's due time stops there: the retry runs at its time, not at midnight. */
    @Test
    void aRetryRunsAtItsDueTimeInTheMiddleOfALongerAdvance() {
        LocalDate monday = clockToAMonday();
        Merchant merchant = newMerchant("new");
        softDeclineTheFirstAuthorize();
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(9_000, "card_ok")).string("id");

        advanceClock("P2D");

        Http.Response captured = awaitState(merchant, paymentId, "captured");
        String secondId = captured.at("attempts").get(1).path("id").asString();
        JsonNode authorized = Simulators.PSP_A.admin().facts(secondId).get(0);
        assertThat(authorized.path("type").asString()).isEqualTo("authorized");
        assertThat(Instant.parse(authorized.path("occurredAt").asString()))
                .isEqualTo(monday.plusDays(1).atTime(15, 0).toInstant(ZoneOffset.UTC));
    }

    /**
     * A retry's new attempt that closes uncounted (risk unavailable) uses up nothing, and with no
     * client to retry it, the retry is scheduled again: the debit is reinitiated two business days
     * later.
     */
    @Test
    void aRetryWhoseAttemptClosesUncountedIsScheduledAgain() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        AtomicInteger asked = new AtomicInteger();
        // A decision for the first attempt, none for the second (the fallback declines an ACH
        // payment over its cap), then decisions again.
        risk.script(
                merchant.id(),
                request -> asked.getAndIncrement() == 1 ? Optional.empty() : Optional.of(RiskDecision.APPROVE));
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(500_001, "bank_debit_failed_r01"))
                        .string("id");

        // Fails Tuesday; Thursday's reinitiation closes uncounted, so it is scheduled for Monday.
        advanceClock("P3D");
        Http.Response rescheduled = getPayment(merchant, paymentId);
        assertThat(rescheduled.string("state")).isEqualTo("retry_scheduled");
        assertThat(rescheduled.at("attempts").get(1).path("counted").asBoolean()).isFalse();

        advanceClock("P4D");

        Http.Response reinitiated = getPayment(merchant, paymentId);
        assertThat(reinitiated.string("state")).isEqualTo("processing");
        assertThat(reinitiated.at("attempts").valueStream().map(a -> a.path("state").asString()).toList())
                .containsExactly("failed", "declined", "processing");
    }

    /** A card soft-declined on every attempt fails on its third: the cap is 3 counted attempts. */
    @Test
    void aThirdSoftDeclineFailsTheCard() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(6_000, "card_soft_decline"))
                        .string("id");

        // Monday's decline retries Tuesday, whose decline retries Wednesday.
        advanceClock("P3D");

        Http.Response failed = getPayment(merchant, paymentId);
        assertThat(failed.string("state")).isEqualTo("failed");
        assertThat(failed.at("attempts").valueStream().map(a -> a.path("state").asString()).toList())
                .containsExactly("failed", "failed", "failed");
        assertThat(ledgerEvents(merchant.id())).isEmpty();
    }

    /**
     * An uncounted attempt doesn't use up the cap: after one closed {@code RISK_UNAVAILABLE}, an
     * R01 debit is still tried three times, the first and Nacha's two reinitiations, and the third
     * failure fails the payment.
     */
    @Test
    void uncountedAttemptsDontCountTowardTheCap() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        AtomicInteger asked = new AtomicInteger();
        // No decision the first time: the fallback declines an ACH payment over its cap.
        risk.script(
                merchant.id(),
                request -> asked.getAndIncrement() == 0 ? Optional.empty() : Optional.of(RiskDecision.APPROVE));
        String key = UUID.randomUUID().toString();
        String body = achPayment(500_001, "bank_debit_failed_r01");
        Http.Response rejected = createPayment(merchant, key, body);
        assertThat(rejected.status()).as(rejected.text()).isEqualTo(503);
        Http.Response retried = createPayment(merchant, key, body);
        assertThat(retried.string("state")).isEqualTo("processing");
        String paymentId = retried.string("id");

        // Fails Tuesday, reinitiated Thursday; fails Friday, reinitiated Tuesday; fails Wednesday.
        advanceClock("P10D");

        Http.Response failed = getPayment(merchant, paymentId);
        assertThat(failed.string("state")).isEqualTo("failed");
        JsonNode attempts = failed.at("attempts");
        assertThat(attempts.valueStream().map(a -> a.path("number").asInt()).toList()).containsExactly(1, 2, 3, 4);
        assertThat(attempts.valueStream().map(a -> a.path("counted").asBoolean()).toList())
                .containsExactly(false, true, true, true);
        assertThat(attempts.valueStream().map(a -> a.path("state").asString()).toList())
                .containsExactly("declined", "failed", "failed", "failed");
    }

    /** {@code POST /payments/{id}/cancel} from <i>retry scheduled</i> fails the payment: no retry follows. */
    @Test
    void cancelStopsAScheduledRetry() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(7_000, "card_soft_decline"))
                        .string("id");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("retry_scheduled");
        String key = UUID.randomUUID().toString();

        Http.Response canceled = cancel(merchant, paymentId, key);

        assertThat(canceled.status()).as(canceled.text()).isEqualTo(200);
        assertThat(canceled.string("state")).isEqualTo("failed");
        assertThat(cancel(merchant, paymentId, key).text()).isEqualTo(canceled.text());
        advanceClock("P2D");
        Http.Response failed = getPayment(merchant, paymentId);
        assertThat(failed.string("state")).isEqualTo("failed");
        assertThat(failed.at("attempts").size()).isEqualTo(1);
        assertThat(paymentEvents(paymentId).getLast().payload().path("transition").path("from").asString())
                .isEqualTo("retry_scheduled");
    }

    /**
     * A payment left in <i>created</i> after an uncounted attempt, which the client never retries,
     * is canceled by the sweeper 7 days later on the simulated clock, with no new attempt.
     */
    @Test
    void aPaymentAbandonedInCreatedIsCanceledAfterSevenDays() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.empty());
        String key = UUID.randomUUID().toString();
        String body = achPayment(600_000, "bank_ok");
        Http.Response rejected = createPayment(merchant, key, body);
        assertThat(rejected.status()).as(rejected.text()).isEqualTo(503);
        String paymentId = rejected.string("paymentId");

        advanceClock("P6DT23H");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("created");

        advanceClock("PT1H");

        Http.Response canceled = getPayment(merchant, paymentId);
        assertThat(canceled.string("state")).isEqualTo("canceled");
        assertThat(canceled.at("attempts").size()).isEqualTo(1);
        assertThat(canceled.at("attempts").get(0).path("state").asString()).isEqualTo("declined");
        assertThat(risk.requests(merchant.id())).hasSize(1);
        assertThat(paymentEvents(paymentId).getLast().payload().path("transition").path("from").asString())
                .isEqualTo("created");

        // The uncounted attempt's 503 was never saved, so the key can still be replayed: the
        // canceled payment stays canceled, and opens no attempt.
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.APPROVE));
        Http.Response replay = createPayment(merchant, key, body);
        assertThat(replay.status()).as(replay.text()).isEqualTo(409);
        assertThat(replay.string("error")).isEqualTo("payment_canceled");
        assertThat(replay.string("paymentId")).isEqualTo(paymentId);
        Http.Response still = getPayment(merchant, paymentId);
        assertThat(still.string("state")).isEqualTo("canceled");
        assertThat(still.at("attempts").size()).isEqualTo(1);
    }

    /**
     * A revoked mandate blocks another attempt: an R01 debit waiting to be reinitiated fails
     * instead, with no new attempt, once another payment's unauthorized code revokes the mandate.
     */
    @Test
    void aRevokedMandateBlocksTheReinitiation() {
        clockToAMonday();
        Merchant merchant = newMerchant("new");
        String token = "bank_debit_failed_r01";
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(40_000, token)).string("id");
        advanceClock("P1D");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("retry_scheduled");

        // Tuesday: another payment with the token fails R10, the payer saying it never authorized it.
        Http.Response other = createPayment(merchant, UUID.randomUUID().toString(), achPayment(10_000, token));
        String otherAttemptId = other.at("attempts").get(0).path("id").asString();
        awaitInboxSettled(Simulators.PSP_A, otherAttemptId);
        String unauthorized =
                Simulators.PSP_A.admin().facts(otherAttemptId).get(0).toString()
                        .replaceFirst("\"eventId\":\"[^\"]*\"", "\"eventId\":\"evt_r10_" + UUID.randomUUID() + "\"")
                        .replace(
                                "\"type\":\"debit_processing\"",
                                "\"type\":\"debit_failed\",\"pspCode\":\"R10\",\"returnCategory\":\"unauthorized\"");
        assertThat(postWebhook("psp-a", unauthorized, signature(Simulators.secret("psp-a"), Instant.now(), unauthorized))
                        .status())
                .isEqualTo(200);
        awaitState(merchant, other.string("id"), "failed");

        // Thursday, when the reinitiation was due.
        advanceClock("P2D");

        Http.Response failed = getPayment(merchant, paymentId);
        assertThat(failed.string("state")).isEqualTo("failed");
        assertThat(failed.at("attempts").size()).isEqualTo(1);
    }

    private Http.Response cancel(Merchant merchant, String paymentId, String key) {
        return http().post("/payments/" + paymentId + "/cancel", merchant.auth(key), "");
    }

    /**
     * The PSP soft-declines the authorize of the first attempt it is asked to authorize, and only
     * that attempt's: a later attempt reaches the simulator.
     */
    private void softDeclineTheFirstAuthorize() {
        AtomicReference<String> first = new AtomicReference<>();
        pspCalls.fault(
                call -> call.operation().equals("authorize")
                        && (first.compareAndSet(null, call.attemptId()) || call.attemptId().equals(first.get())),
                call -> new PspResult.Declined(true, "insufficient_funds"));
    }
}
