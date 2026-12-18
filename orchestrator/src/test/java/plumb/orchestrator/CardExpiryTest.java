package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import plumb.outbox.OutboxEvent;

/**
 * Card expiry (#97): an authorization never captured lapses at the PSP 7 days after it was given
 * (calendar time). The PSP's <i>expired</i> fact moves the payment to <i>expired</i> and posts
 * nothing; the ledger's expiry job, a due job the clock runs at the end of each step, closes the
 * pending entry once its grace period (1 hour) has passed too. Both happen as the orchestrator's
 * clock advance drives the PSP past the expiry.
 *
 * <p>The capture worker is paused, as if it were down (failure-mode row 24), so the payment stays
 * <i>authorized</i>.
 */
class CardExpiryTest extends OrchestratorTestBase {

    @Autowired CaptureWorker captureWorker;

    @BeforeEach
    void pauseCaptureWorker() {
        captureWorker.pause();
    }

    @AfterEach
    void resumeCaptureWorker() {
        OrchestratorRelay.INSTANCE.delayWebhooks(Duration.ZERO);
        captureWorker.resume();
    }

    /**
     * Webhooks are slowed here, so the PSP's <i>expired</i> fact reaches the orchestrator well after
     * the PSP emits it: the advance still answers only once the fact is in, and the expiry job runs
     * after it.
     */
    @Test
    void anAuthorizationNeverCapturedEndsExpiredAndTheExpiryJobClosesItsPendingEntry() {
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(30_000, "card_ok"));
        assertThat(created.string("state")).isEqualTo("authorized");
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        OrchestratorRelay.INSTANCE.delayWebhooks(Duration.ofMillis(500));

        Http.Response advanced = advanceClock("P8D");

        assertThat(advanced.status()).as(advanced.text()).isEqualTo(200);
        Http.Response payment = getPayment(merchant, paymentId);
        assertThat(payment.string("state")).isEqualTo("expired");
        assertThat(payment.at("attempts").get(0).path("state").asString()).isEqualTo("expired");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "expired");
        List<OutboxEvent> entries = ledgerEvents(merchant.id());
        assertThat(entries).extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "VOID");
        assertThat(entries.get(1).payload().path("business_key").asString())
                .isEqualTo("payment:" + paymentId + ":expiry");
        assertThat(entries.get(1).payload().path("closed_pending_entry").asString())
                .isEqualTo(entries.get(0).payload().path("entry_id").asString());
        OutboxEvent expired = paymentEvents(paymentId).getLast();
        assertThat(expired.payload().path("state").asString()).isEqualTo("expired");
        assertThat(expired.id()).as("the payment expired before the expiry job ran").isLessThan(entries.get(1).id());
    }

    @Test
    void thePendingEntryStaysOpenUntilTheGracePeriodHasPassed() {
        Merchant merchant = newMerchant("new");
        Instant authorizedAt = clockNow();
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(15_000, "card_ok"))
                        .string("id");

        setClock(authorizedAt.plus(Duration.ofDays(7)).plus(Duration.ofMinutes(30)));

        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("expired");
        assertThat(ledgerEvents(merchant.id())).extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION");

        setClock(authorizedAt.plus(Duration.ofDays(7)).plus(Duration.ofMinutes(90)));

        assertThat(ledgerEvents(merchant.id())).extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "VOID");
    }

    /** A card held in review still lapses at the PSP, with no analyst decision (#100). */
    @Test
    void aCardInReviewEndsExpiredWhenThePspExpiresIt() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(30_000, "card_ok"));
        assertThat(created.string("state")).isEqualTo("in_review");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        advanceClock("P8D");

        assertThat(getPayment(merchant, created.string("id")).string("state")).isEqualTo("expired");
        assertThat(outcomes(awaitInboxSettled(Simulators.PSP_A, attemptId)))
                .endsWith("expired:applied");
        assertThat(ledgerEvents(merchant.id())).extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "VOID");
    }

    /** Expired is final: the capture worker, back, finds nothing to capture. */
    @Test
    void anExpiredPaymentIsNeverCaptured() {
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(9_900, "card_ok"))
                        .string("id");
        advanceClock("P8D");

        captureWorker.resume();
        captureWorker.captureAll();

        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("expired");
        assertThat(ledgerEvents(merchant.id())).extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "VOID");
    }
}
