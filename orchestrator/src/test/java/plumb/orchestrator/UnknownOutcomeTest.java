package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Unknown outcomes (#101, failure-mode row 15): a PSP call with no answer that says what happened
 * commits the call's unknown-outcome state and replies 202 with it, saved and replayed, with no
 * status query in the request. A PSP fact resolves it later.
 *
 * <p>PSP A holds each payment's first fact here (its chaos profile), so the webhook can't win the
 * race with the request: a clock move releases it.
 */
class UnknownOutcomeTest extends OrchestratorTestBase {

    @Autowired CaptureWorker captureWorker;

    @AfterEach
    void clearChaos() {
        Simulators.PSP_A.admin().clearChaos();
    }

    @Test
    void aTimeoutAfterAuthorizeLeavesAuthorizationUnknownUntilTheWebhookResolvesIt() {
        Simulators.PSP_A.admin().chaos("{\"seed\":1,\"outOfOrderWebhookRate\":1.0}");
        Merchant merchant = newMerchant("new");
        String key = UUID.randomUUID().toString();
        String body = cardPayment(12_000, "card_timeout_after_authorize");

        Http.Response created = createPayment(merchant, key, body);

        assertThat(created.status()).as(created.text()).isEqualTo(202);
        assertThat(created.string("state")).isEqualTo("authorization_unknown");
        assertThat(created.at("attempts").get(0).path("state").asString()).isEqualTo("authorization_unknown");
        assertThat(createPayment(merchant, key, body).text()).isEqualTo(created.text());
        assertThat(ledgerEvents(merchant.id())).isEmpty();

        // The held authorized fact goes out with the next clock move.
        advanceClock("PT1M");

        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        awaitState(merchant, paymentId, "captured");
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "captured");
        // The saved response is replayed unchanged: clients read the current state with GET.
        assertThat(createPayment(merchant, key, body).text()).isEqualTo(created.text());
    }

    /**
     * Found by the gate's property test (#105): the authorize's answer and its <i>authorized</i>
     * webhook are both lost, and the clock passes the authorization's expiry before anything
     * resolves the unknown outcome. PSP A's <i>expired</i> fact implies the authorization it
     * lapses: the attempt is authorized and expired, and the ledger records the pending entry, which
     * its expiry job closes. Nothing is raised.
     */
    @Test
    void anExpiryWhileTheAuthorizationIsUnknownAppliesTheAuthorizationAndItsExpiry() {
        Simulators.PSP_A.admin().chaos("{\"seed\":1,\"dropWebhookRate\":1.0}");
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(13_000, "card_timeout_after_authorize"));
        assertThat(created.string("state")).isEqualTo("authorization_unknown");
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        Simulators.PSP_A.admin().clearChaos();

        Http.Response advanced = advanceClock("P8D");

        assertThat(advanced.status()).as(advanced.text()).isEqualTo(200);
        Http.Response payment = awaitState(merchant, paymentId, "expired");
        assertThat(payment.at("attempts").get(0).path("state").asString()).isEqualTo("expired");
        assertThat(payment.number("amounts", "authorized")).isEqualTo(13_000);
        assertThat(outcomes(inbox(attemptId))).containsExactly("expired:applied");
        assertThat(breakEvents(paymentId)).isEmpty();
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("business_key").asString())
                .containsExactly("payment:" + paymentId + ":authorization", "payment:" + paymentId + ":expiry");
    }

    /**
     * Failure-mode row 16: the PSP answers {@code NotExecutedRetry} (rate limited). The request
     * resends with the same PSP key after the wait the PSP asks for, within the PSP timeout, and
     * the PSP then authorizes.
     */
    @Test
    void aNotExecutedRetryIsResentWithTheSameKeyAndSucceeds() {
        Merchant merchant = newMerchant("new");

        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(9_000, "card_rate_limited_on_authorize"));

        assertThat(created.status()).as(created.text()).isEqualTo(201);
        assertThat(created.string("state")).isEqualTo("authorized");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        assertThat(pspCalls.calls(attemptId))
                .filteredOn(c -> c.operation().equals("authorize"))
                .extracting(PspCallLog.Call::pspKey)
                .containsExactly(attemptId + ":authorize", attemptId + ":authorize");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).startsWith("authorized");
    }

    /**
     * Failure-mode row 22: the PSP authorized, and T3 then stalls on Postgres. T3 is retried in the
     * request; still stalled, the request answers a retryable 503 that saves nothing and releases
     * the key's lock, and the payment is left <i>authorizing</i>. The replay resends with the same
     * PSP key, the PSP answers as before, and the authorization is recorded once.
     */
    @Test
    void aStallInT3IsRetriedThenLeftForTheReplayWhichAppliesTheAuthorizationOnce() {
        Merchant merchant = newMerchant("new");
        AtomicReference<DatabaseStall> stall = new AtomicReference<>();
        pspCalls.afterCall(
                call -> call.operation().equals("authorize") && call.amount() == 8_765 && stall.get() == null,
                call -> stall.set(DatabaseStall.onPaymentOfAttempt(call.attemptId())));
        String key = UUID.randomUUID().toString();
        String body = cardPayment(8_765, "card_ok");

        Http.Response stalled;
        try {
            stalled = createPayment(merchant, key, body);
        } finally {
            stall.get().end();
        }

        assertThat(stalled.status()).as(stalled.text()).isEqualTo(503);
        assertThat(stalled.string("error")).isEqualTo("service_unavailable");
        assertThat(stalled.headers().firstValue("Retry-After")).hasValue("1");
        Http.Response replay = createPayment(merchant, key, body);
        assertThat(replay.status()).as(replay.text()).isEqualTo(201);
        String attemptId = replay.at("attempts").get(0).path("id").asString();
        awaitState(merchant, replay.string("id"), "captured");
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "captured");
        assertThat(pspCalls.calls(attemptId))
                .filteredOn(c -> c.operation().equals("authorize"))
                .extracting(PspCallLog.Call::pspKey)
                .containsOnly(attemptId + ":authorize");
    }

    /** Failure-mode row 37: a void's T3 stalls after the PSP voided; the replay records it once. */
    @Test
    void aStallInAVoidsT3IsLeftForTheReplayWhichRecordsTheVoidOnce() {
        Merchant merchant = newMerchant("new");
        captureWorker.pause();
        try {
            Http.Response created =
                    createPayment(merchant, UUID.randomUUID().toString(), cardPayment(7_654, "card_ok"));
            assertThat(created.string("state")).isEqualTo("authorized");
            String paymentId = created.string("id");
            AtomicReference<DatabaseStall> stall = new AtomicReference<>();
            pspCalls.afterCall(
                    call -> call.operation().equals("void") && stall.get() == null,
                    call -> stall.set(DatabaseStall.onPaymentOfAttempt(call.attemptId())));
            String key = UUID.randomUUID().toString();

            Http.Response stalled;
            try {
                stalled = http().post("/payments/" + paymentId + "/void", merchant.auth(key), "");
            } finally {
                stall.get().end();
            }

            assertThat(stalled.status()).as(stalled.text()).isEqualTo(503);
            Http.Response replay = http().post("/payments/" + paymentId + "/void", merchant.auth(key), "");
            assertThat(replay.status()).as(replay.text()).isEqualTo(200);
            assertThat(replay.string("state")).isEqualTo("voided");
            assertThat(ledgerEvents(merchant.id()))
                    .extracting(e -> e.payload().path("kind").asString())
                    .containsExactly("AUTHORIZATION", "VOID");
        } finally {
            captureWorker.resume();
        }
    }
}
