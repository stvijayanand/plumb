package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Card void (#95): a merchant releases an authorization it no longer wants. {@code POST
 * /payments/{id}/void} moves an <i>authorized</i> or <i>in review</i> card payment through
 * <i>voiding</i>, the PSP void
 * keyed {@code <attempt id>:void}, to <i>voided</i>, and the ledger closes the pending entry with a
 * void and posts nothing. From any other state the void is rejected and changes nothing.
 *
 * <p>The capture worker is paused while a test needs a payment to stay <i>authorized</i>, as if it
 * were down (failure-mode row 24); otherwise it would capture the payment within moments.
 */
class VoidTest extends OrchestratorTestBase {

    @Autowired CaptureWorker captureWorker;

    @BeforeEach
    void pauseCaptureWorker() {
        captureWorker.pause();
    }

    @AfterEach
    void resumeCaptureWorker() {
        captureWorker.resume();
    }

    @Test
    void anAuthorizedCardPaymentIsVoidedAndItsPendingEntryClosedWithNothingPosted() {
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(20_000, "card_ok"));
        assertThat(created.string("state")).isEqualTo("authorized");
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        Http.Response voided = voidPayment(merchant, paymentId, UUID.randomUUID().toString());

        assertThat(voided.status()).as(voided.text()).isEqualTo(200);
        assertThat(voided.string("state")).isEqualTo("voided");
        assertThat(voided.at("attempts").get(0).path("state").asString()).isEqualTo("voided");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("voided");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "voided");
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "VOID");
        assertThat(ledgerEvents(merchant.id()).get(1).payload().path("closed_pending_entry").asString())
                .isEqualTo(ledgerEvents(merchant.id()).get(0).payload().path("entry_id").asString());
        assertThat(paymentEvents(paymentId))
                .extracting(e -> e.payload().path("state").asString())
                .endsWith("voiding", "voiding", "voided", "voided");

        // The capture worker, back, finds nothing to capture.
        captureWorker.resume();
        captureWorker.captureAll();
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("voided");
    }

    /** A card held in review can be voided by its merchant, before any analyst decides (#100). */
    @Test
    void aCardPaymentInReviewIsVoided() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.REVIEW));
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(20_000, "card_ok"));
        assertThat(created.string("state")).isEqualTo("in_review");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        Http.Response voided = voidPayment(merchant, created.string("id"), UUID.randomUUID().toString());

        assertThat(voided.status()).as(voided.text()).isEqualTo(200);
        assertThat(voided.string("state")).isEqualTo("voided");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "voided");
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "VOID");
    }

    /**
     * The payment's row lock decides: whichever of the void and the capture worker moves the
     * payment out of <i>authorized</i> first goes on, and the other leaves it alone. Run several
     * times, so either may win.
     */
    @RepeatedTest(8)
    void aVoidRacingTheCaptureWorkerLeavesOneClosingEntry() throws Exception {
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(40_000, "card_ok"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        CyclicBarrier start = new CyclicBarrier(2);
        Http.Response voided;
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            Future<Http.Response> voiding =
                    threads.submit(
                            () -> {
                                start.await(10, TimeUnit.SECONDS);
                                return voidPayment(merchant, paymentId, UUID.randomUUID().toString());
                            });
            Future<Boolean> capturing =
                    threads.submit(
                            () -> {
                                start.await(10, TimeUnit.SECONDS);
                                return captureWorker.captureNext();
                            });
            voided = voiding.get(30, TimeUnit.SECONDS);
            capturing.get(30, TimeUnit.SECONDS);
        }

        String state = getPayment(merchant, paymentId).string("state");
        assertThat(state).isIn("voided", "captured");
        List<String> entries =
                ledgerEvents(merchant.id()).stream().map(e -> e.payload().path("kind").asString()).toList();
        List<String> facts = Simulators.PSP_A.admin().factTypes(attemptId);
        if (state.equals("voided")) {
            assertThat(voided.status()).as(voided.text()).isEqualTo(200);
            assertThat(entries).containsExactly("AUTHORIZATION", "VOID");
            assertThat(facts).containsExactly("authorized", "voided");
        } else {
            assertThat(voided.status()).as(voided.text()).isEqualTo(409);
            assertThat(entries).containsExactly("AUTHORIZATION", "CAPTURE");
            assertThat(facts).containsExactly("authorized", "captured");
        }
    }

    @Test
    void aVoidOfACapturedPaymentIsRejectedAndChangesNothing() {
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(30_000, "card_ok"))
                        .string("id");
        captureWorker.resume();
        Http.Response captured = awaitState(merchant, paymentId, "captured");
        int events = paymentEvents(paymentId).size();
        String key = UUID.randomUUID().toString();

        Http.Response rejected = voidPayment(merchant, paymentId, key);

        assertThat(rejected.status()).as(rejected.text()).isEqualTo(409);
        assertThat(rejected.string("error")).isEqualTo("payment_not_voidable");
        assertThat(rejected.string("reason")).isEqualTo("captured");
        assertThat(getPayment(merchant, paymentId).text()).isEqualTo(captured.text());
        assertThat(paymentEvents(paymentId)).hasSize(events);
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE");
        String attemptId = captured.at("attempts").get(0).path("id").asString();
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "captured");
        // A business 4xx is saved and replayed (ADR 0007).
        assertThat(voidPayment(merchant, paymentId, key).text()).isEqualTo(rejected.text());
    }

    @Test
    void aVoidOfADeclinedPaymentIsRejectedAndChangesNothing() {
        Merchant merchant = newMerchant("new");
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.DECLINE));
        Http.Response declined =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(30_000, "card_ok"));
        String paymentId = declined.string("paymentId");
        Http.Response before = getPayment(merchant, paymentId);
        assertThat(before.string("state")).isEqualTo("declined");
        int events = paymentEvents(paymentId).size();
        String key = UUID.randomUUID().toString();

        Http.Response rejected = voidPayment(merchant, paymentId, key);

        assertThat(rejected.status()).as(rejected.text()).isEqualTo(409);
        assertThat(rejected.string("error")).isEqualTo("payment_not_voidable");
        assertThat(rejected.string("reason")).isEqualTo("declined");
        assertThat(getPayment(merchant, paymentId).text()).isEqualTo(before.text());
        assertThat(paymentEvents(paymentId)).hasSize(events);
        assertThat(ledgerEvents(merchant.id())).isEmpty();
        String attemptId = before.at("attempts").get(0).path("id").asString();
        assertThat(Simulators.PSP_A.admin().facts(attemptId)).isEmpty();
        assertThat(voidPayment(merchant, paymentId, key).text()).isEqualTo(rejected.text());
    }

    /** ACH has no authorization to release: a void is rejected, and the debit goes on. */
    @Test
    void aVoidOfAnAchPaymentIsRejectedAndChangesNothing() {
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), achPayment(30_000, "bank_ok"));
        assertThat(created.string("state")).isEqualTo("processing");
        String paymentId = created.string("id");
        int events = paymentEvents(paymentId).size();
        String key = UUID.randomUUID().toString();

        Http.Response rejected = voidPayment(merchant, paymentId, key);

        assertThat(rejected.status()).as(rejected.text()).isEqualTo(409);
        assertThat(rejected.string("error")).isEqualTo("payment_not_voidable");
        assertThat(rejected.string("reason")).isEqualTo("processing");
        assertThat(getPayment(merchant, paymentId).text()).isEqualTo(created.text());
        assertThat(paymentEvents(paymentId)).hasSize(events);
        assertThat(ledgerEvents(merchant.id())).isEmpty();
        String attemptId = created.at("attempts").get(0).path("id").asString();
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("debit_processing");
        assertThat(voidPayment(merchant, paymentId, key).text()).isEqualTo(rejected.text());
    }

    @Test
    void anotherMerchantsPaymentIsNotFoundAndItsKeySavesNothing() {
        Merchant owner = newMerchant("new");
        Merchant other = newMerchant("new");
        String paymentId =
                createPayment(owner, UUID.randomUUID().toString(), cardPayment(10_000, "card_ok"))
                        .string("id");
        String key = UUID.randomUUID().toString();

        assertThat(voidPayment(other, paymentId, key).status()).isEqualTo(404);
        assertThat(getPayment(owner, paymentId).string("state")).isEqualTo("authorized");
        // Nothing was saved under the key: the other merchant can use it again.
        String ownPayment =
                createPayment(other, key, cardPayment(10_000, "card_ok")).string("id");
        assertThat(getPayment(other, ownPayment).status()).isEqualTo(200);
    }

    @Test
    void aVoidNeedsAnIdempotencyKey() {
        Merchant merchant = newMerchant("new");
        String paymentId =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(10_000, "card_ok"))
                        .string("id");

        Http.Response response = http().post("/payments/" + paymentId + "/void", merchant.auth(), "");

        assertThat(response.status()).isEqualTo(400);
        assertThat(response.string("reason")).isEqualTo("idempotency_key_required");
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("authorized");
    }

    Http.Response voidPayment(Merchant merchant, String paymentId, String idempotencyKey) {
        return http().post("/payments/" + paymentId + "/void", merchant.auth(idempotencyKey), "");
    }
}
