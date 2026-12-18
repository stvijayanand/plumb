package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import plumb.outbox.OutboxEvent;
import tools.jackson.databind.JsonNode;

/**
 * Webhook intake and the inbox (#96): {@code POST /webhooks/{psp}} stores a PSP fact once, signed
 * with that PSP's secret, and the inbox worker applies it through the same apply-PSP-fact function
 * as the request's T3. A fact is applied if a transition exists, ignored if the attempt has already
 * been through the state it implies, and otherwise raised as a reconciliation break.
 *
 * <p>The simulators deliver their webhooks over real HTTP; a test that forges a fact signs it as a
 * PSP would. What the inbox holds is read back through the admin API.
 */
class WebhookTest extends OrchestratorTestBase {

    @Autowired CaptureWorker captureWorker;

    /**
     * Paused while a test needs a payment to stay <i>authorized</i>, as if it were down
     * (failure-mode row 24).
     */
    @AfterEach
    void resumeCaptureWorker() {
        captureWorker.resume();
    }

    @Test
    void aWebhookWithABadSignatureIsRejectedAndStoredNowhere() {
        // A hard decline leaves the payment authorizing, so a forged authorization would apply.
        captureWorker.pause();
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(merchant, UUID.randomUUID().toString(), cardPayment(10_000, "card_hard_decline"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        String forged = authorizedFact("psp-a", "evt_forged_" + UUID.randomUUID(), attemptId, 10_000);

        Http.Response rejected =
                postWebhook("psp-a", forged, signature("whsec_someone_else", Instant.now(), forged));
        Http.Response unsigned = http().post("/webhooks/psp-a", Map.of(), forged);
        Http.Response otherPsp =
                postWebhook("psp-b", forged, signature(Simulators.secret("psp-b"), Instant.now(), forged));

        assertThat(rejected.status()).as(rejected.text()).isEqualTo(400);
        assertThat(unsigned.status()).as(unsigned.text()).isEqualTo(400);
        // Signed by PSP B, but the fact says it is PSP A's.
        assertThat(otherPsp.status()).as(otherPsp.text()).isEqualTo(400);
        assertThat(inbox(attemptId)).isEmpty();
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("authorizing");

        // Signed with PSP A's secret, the same fact is stored and applied.
        Http.Response accepted =
                postWebhook("psp-a", forged, signature(Simulators.secret("psp-a"), Instant.now(), forged));

        assertThat(accepted.status()).as(accepted.text()).isEqualTo(200);
        awaitState(merchant, paymentId, "authorized");
        assertThat(inbox(attemptId)).extracting(f -> f.path("outcome").asString()).containsExactly("applied");
    }

    @Test
    void aFactDeliveredTwiceIsStoredOnceAndAppliedOnce() {
        // Every fact of this payment is delivered twice, with the same event id, besides coming
        // in the answers to the authorize and the capture.
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(
                        merchant, UUID.randomUUID().toString(), cardPayment(25_000, "card_duplicate_webhooks"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        awaitState(merchant, paymentId, "captured");

        List<JsonNode> stored = awaitInboxSettled(Simulators.PSP_A, attemptId);

        assertThat(stored).extracting(f -> f.path("type").asString()).containsExactly("authorized", "captured");
        assertThat(stored).extracting(f -> f.path("eventId").asString()).doesNotHaveDuplicates();
        // Whichever of the answer and the webhook came first applied the fact; the other found it
        // applied.
        assertThat(stored).extracting(f -> f.path("outcome").asString()).allMatch(o -> o.equals("applied") || o.equals("ignored"));
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE");
        assertThat(paymentEvents(paymentId))
                .extracting(e -> e.payload().path("state").asString())
                .containsExactly(
                        "created", "created", "authorizing", "authorizing", "authorized", "authorized",
                        "capturing", "capturing", "captured", "captured");

        // A third delivery, signed as PSP A would, is acknowledged and changes nothing.
        String body = Simulators.PSP_A.admin().facts(attemptId).get(0).toString();
        Http.Response again =
                postWebhook("psp-a", body, signature(Simulators.secret("psp-a"), Instant.now(), body));
        assertThat(again.status()).as(again.text()).isEqualTo(200);
        assertThat(inbox(attemptId)).hasSize(2);
        assertThat(ledgerEvents(merchant.id())).hasSize(2);
    }

    /**
     * Failure-mode row 21: PSP A answers the authorize 2 seconds late, but sends its webhook at
     * once, so the inbox worker applies the authorization while the request still waits for the
     * answer. T3 then finds it applied, and still saves and answers its response.
     */
    @Test
    void aWebhookThatArrivesBeforeT3CommitsIsAppliedOnceAndTheRequestStillGetsItsSavedResponse() {
        captureWorker.pause();
        Merchant merchant = newMerchant("new");
        String key = UUID.randomUUID().toString();
        String body = cardPayment(15_000, "card_ok");
        Http.Response created;
        Simulators.PSP_A.admin().chaos("{\"seed\":96,\"latencyRate\":1.0,\"latency\":\"PT2S\"}");
        try {
            created = createPayment(merchant, key, body);
        } finally {
            Simulators.PSP_A.admin().clearChaos();
        }

        assertThat(created.status()).as(created.text()).isEqualTo(201);
        assertThat(created.string("state")).isEqualTo("authorized");
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        // Applied from the inbox: when T3 came to it, it was applied already.
        assertThat(awaitInboxSettled(Simulators.PSP_A, attemptId))
                .extracting(f -> f.path("type").asString() + ":" + f.path("outcome").asString())
                .containsExactly("authorized:applied");
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION");
        assertThat(paymentEvents(paymentId))
                .extracting(e -> e.payload().path("state").asString())
                .containsExactly("created", "created", "authorizing", "authorizing", "authorized", "authorized");
        // The saved response is what a replay gets.
        assertThat(createPayment(merchant, key, body).text()).isEqualTo(created.text());
    }

    /**
     * PSP A holds this payment's first fact until its second, then delivers them newest first:
     * <i>captured</i>, then <i>authorized</i>. The attempt has been through both states by then,
     * so both are ignored.
     */
    @Test
    void outOfOrderFactsAreIgnoredWithoutChangingState() {
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(
                        merchant, UUID.randomUUID().toString(), cardPayment(12_000, "card_out_of_order_webhooks"));
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();
        Http.Response captured = awaitState(merchant, paymentId, "captured");

        List<JsonNode> stored = awaitInboxSettled(Simulators.PSP_A, attemptId);

        // The captured webhook may come before the capture worker's T3 and apply the capture
        // itself; the authorized one comes after both, and is ignored.
        assertThat(outcomes(stored)).isIn(List.of("captured:ignored", "authorized:ignored"), List.of("captured:applied", "authorized:ignored"));
        assertThat(getPayment(merchant, paymentId).text()).isEqualTo(captured.text());
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE");
        assertThat(paymentEvents(paymentId)).hasSize(10);
        assertThat(breakEvents(paymentId)).isEmpty();
    }

    /**
     * Failure-mode row 31, from the simulator's contradiction scenario: right after authorizing,
     * PSP A voids the authorization on its own, a void Plumb never asked for. The payment is never
     * <i>voiding</i>, whichever of <i>authorizing</i>, <i>authorized</i> and <i>capturing</i> it is
     * in when the fact arrives, so the fact can be neither applied nor ignored: it is raised as a
     * reconciliation break, and changes nothing. The capture worker runs as usual meanwhile; its
     * capture then finds the payment voided at the PSP, and leaves it <i>capturing</i>.
     */
    @Test
    void aContradictoryFactRaisesAReconciliationBreakAndChangesNothing() {
        Merchant merchant = newMerchant("new");
        Http.Response created =
                createPayment(
                        merchant, UUID.randomUUID().toString(), cardPayment(18_000, "card_unrequested_void"));
        assertThat(created.string("state")).isEqualTo("authorized");
        String paymentId = created.string("id");
        String attemptId = created.at("attempts").get(0).path("id").asString();

        List<JsonNode> stored = awaitInboxSettled(Simulators.PSP_A, attemptId);
        awaitState(merchant, paymentId, "capturing");

        // The authorized webhook may come before T3 and apply the authorization itself.
        assertThat(outcomes(stored))
                .isIn(List.of("authorized:ignored", "voided:break"), List.of("authorized:applied", "voided:break"));
        // Nothing the void would have done: no voided state, no void in the ledger.
        assertThat(paymentEvents(paymentId))
                .extracting(e -> e.payload().path("state").asString())
                .doesNotContain("voiding", "voided");
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION");
        List<OutboxEvent> breaks = breakEvents(paymentId);
        assertThat(breaks).hasSize(1);
        OutboxEvent raised = breaks.get(0);
        assertThat(raised.topic()).isEqualTo("payments");
        assertThat(raised.payload().path("kind").asString()).isEqualTo("contradictory_fact");
        assertThat(raised.payload().path("payment_id").asString()).isEqualTo(paymentId);
        assertThat(raised.payload().path("attempt_state").asString()).isIn("authorizing", "authorized", "capturing");
        assertThat(raised.payload().path("fact_type").asString()).isEqualTo("voided");
        assertThat(raised.payload().path("psp_event_id").asString()).isEqualTo(stored.get(1).path("eventId").asString());

        // The same fact again raises nothing more.
        String body = Simulators.PSP_A.admin().facts(attemptId).get(1).toString();
        assertThat(postWebhook("psp-a", body, signature(Simulators.secret("psp-a"), Instant.now(), body)).status())
                .isEqualTo(200);
        assertThat(awaitInboxSettled(Simulators.PSP_A, attemptId)).hasSize(2);
        assertThat(breakEvents(paymentId)).hasSize(1);
        assertThat(getPayment(merchant, paymentId).string("state")).isEqualTo("capturing");
    }

    // ---- Helpers. ----

    /** Each stored fact as {@code <type>:<outcome>}. */
    static List<String> outcomes(List<JsonNode> stored) {
        return stored.stream().map(f -> f.path("type").asString() + ":" + f.path("outcome").asString()).toList();
    }

    /** The {@code break.raised} events of a payment's reconciliation breaks, oldest first. */
    List<OutboxEvent> breakEvents(String paymentId) {
        return paymentEvents(paymentId).stream().filter(e -> e.type().equals("break.raised")).toList();
    }

    /**
     * Waits until every fact the simulator recorded for the attempt has been delivered, so is in
     * the inbox, and the inbox worker has applied each: the facts the inbox holds for it.
     */
    List<JsonNode> awaitInboxSettled(Simulators.Simulator psp, String attemptId) {
        await(
                () -> psp.admin().deliveries(attemptId),
                deliveries -> !deliveries.isEmpty() && deliveries.values().stream().allMatch("delivered"::equals),
                "every fact of attempt " + attemptId + " delivered");
        return await(
                () -> inbox(attemptId),
                facts ->
                        facts.size() >= psp.admin().deliveries(attemptId).size()
                                && facts.stream().noneMatch(f -> f.path("outcome").isNull()),
                "every fact of attempt " + attemptId + " applied");
    }

    /** A PSP fact as the simulator writes it. */
    static String authorizedFact(String psp, String eventId, String attemptId, long amount) {
        return """
                {"psp":"%s","eventId":"%s","type":"authorized","attemptId":"%s","pspReference":"pay_forged",\
                "amount":%d,"paymentAmount":%d,"capturedAmount":0,"refundedAmount":0,"currency":"USD",\
                "occurredAt":"%s"}"""
                .formatted(psp, eventId, attemptId, amount, amount, Simulators.CLOCK_START);
    }

    /** A {@code Psp-Signature}: {@code t=<unix seconds>,v1=<hex HMAC-SHA256 of "<t>.<body>">}. */
    static String signature(String secret, Instant at, String body) {
        long t = at.getEpochSecond();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] v1 = mac.doFinal((t + "." + body).getBytes(StandardCharsets.UTF_8));
            return "t=" + t + ",v1=" + HexFormat.of().formatHex(v1);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    Http.Response postWebhook(String psp, String body, String signature) {
        return http().post("/webhooks/" + psp, Map.of("Psp-Signature", signature), body);
    }

    /** The PSP facts the inbox holds for an attempt, in the order they were stored. */
    List<JsonNode> inbox(String attemptId) {
        Http.Response response = http().get("/admin/inbox?attemptId=" + attemptId);
        assertThat(response.status()).as(response.text()).isEqualTo(200);
        return response.at("facts").valueStream().toList();
    }
}
