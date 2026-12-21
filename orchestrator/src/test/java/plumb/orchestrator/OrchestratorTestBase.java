package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import javax.crypto.spec.SecretKeySpec;
import javax.crypto.Mac;
import java.util.HexFormat;
import java.security.GeneralSecurityException;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import plumb.ledger.Ledger;
import plumb.outbox.Outbox;
import plumb.outbox.OutboxEvent;
import plumb.testsupport.PlumbKafka;
import plumb.testsupport.PlumbPostgres;
import tools.jackson.databind.JsonNode;

/**
 * The orchestrator as its clients see it: the application on a random port, against the shared
 * Postgres and Kafka containers and PSP A and PSP B running in the test JVM. Tests call the payment API and
 * the admin API over HTTP, and read results back through {@code GET} endpoints, the ledger's
 * query interface and the outbox's query for tests: never the orchestrator's tables.
 *
 * <p>Failures are injected from outside the API, never read back through it: the risk stub is
 * scripted per merchant ({@link RiskStub}), which records only scripted merchants' requests; a
 * Postgres stall is a row lock held on a connection of the test's own ({@link DatabaseStall}); a
 * crash just before a PSP call, or an answer the PSP never gave, is scripted on the orchestrator's
 * side of the network ({@link PspCallLog}), which also records each call's PSP key; the
 * idempotency record purge runs at a time the test gives, and the capture worker can be paused, as
 * if it were down (failure-mode row 24), so a payment stays <i>authorized</i>; a race test runs one
 * of its passes against a request. Only one application context runs a capture worker at a time: a
 * test class with a context of its own closes it after itself ({@code @DirtiesContext}). The risk
 * deadline is a minute here, so a test can hold a request in its risk call; the risk tests that
 * need the real 100 ms have contexts of their own.
 */
@SpringBootTest(
        classes = {OrchestratorApplication.class, PspCallLog.Config.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "plumb.orchestrator.capture-worker.interval=50ms",
            "plumb.orchestrator.inbox-worker.interval=50ms",
            "plumb.outbox.relay.poll-interval=50ms",
            "plumb.orchestrator.psp-timeout=5s",
            // Long, so a test can hold a request in its risk call; RiskFallbackTest and
            // RiskCircuitBreakerTest run with the real 100 ms.
            "plumb.orchestrator.risk.deadline=1m"
        })
abstract class OrchestratorTestBase {

    @DynamicPropertySource
    static void dependencies(DynamicPropertyRegistry registry) {
        PlumbPostgres.registerProperties(registry);
        PlumbKafka.registerProperties(registry);
        registry.add("plumb.orchestrator.clock-start", Simulators.CLOCK_START::toString);
        registry.add("plumb.orchestrator.psps.psp-a.url", Simulators.PSP_A.url()::toString);
        registry.add("plumb.orchestrator.psps.psp-b.url", Simulators.PSP_B_PROXY.url()::toString);
        registry.add("plumb.orchestrator.psps.psp-a.webhook-secret", () -> Simulators.secret("psp-a"));
        registry.add("plumb.orchestrator.psps.psp-b.webhook-secret", () -> Simulators.secret("psp-b"));
    }

    /** The simulators' webhooks go to this test's orchestrator. */
    @BeforeEach
    void receiveWebhooks() {
        OrchestratorRelay.INSTANCE.forwardTo(URI.create("http://localhost:" + port));
    }

    @LocalServerPort int port;
    @Autowired Ledger ledger;
    @Autowired Outbox outbox;
    @Autowired TransactionTemplate transactions;
    @Autowired RiskStub risk;
    @Autowired PspCallLog pspCalls;

    @AfterEach
    void clearPspFaults() {
        pspCalls.clearFaults();
    }

    Http http() {
        return new Http(URI.create("http://localhost:" + port));
    }

    /** A merchant no other test uses, created through the admin API; its API key. */
    Merchant newMerchant(String tier) {
        String merchantId = "merchant-" + UUID.randomUUID();
        String apiKey = "sk_test_" + UUID.randomUUID();
        Http.Response created = createMerchant(merchantId, tier, apiKey);
        assertThat(created.status()).as(created.text()).isEqualTo(201);
        return new Merchant(merchantId, apiKey);
    }

    Http.Response createMerchant(String merchantId, String tier, String apiKey) {
        return http().post(
                        "/admin/merchants",
                        Map.of(),
                        """
                        {"merchantId":"%s","tier":"%s","apiKey":"%s"}"""
                                .formatted(merchantId, tier, apiKey));
    }

    record Merchant(String id, String apiKey) {

        Map<String, String> auth() {
            return Map.of("Authorization", "Bearer " + apiKey);
        }

        Map<String, String> auth(String idempotencyKey) {
            return Map.of("Authorization", "Bearer " + apiKey, "Idempotency-Key", idempotencyKey);
        }
    }

    static String cardPayment(long amount, String cardToken) {
        return """
                {"amount":%d,"method":"card","pspToken":"%s","invoiceReference":"inv-%s"}"""
                .formatted(amount, cardToken, UUID.randomUUID());
    }

    static String achPayment(long amount, String bankAccountToken) {
        return """
                {"amount":%d,"method":"ach","pspToken":"%s","invoiceReference":"inv-%s"}"""
                .formatted(amount, bankAccountToken, UUID.randomUUID());
    }

    Http.Response createPayment(Merchant merchant, String idempotencyKey, String body) {
        return http().post("/payments", merchant.auth(idempotencyKey), body);
    }

    /** Refunds {@code amount} cents of the payment. */
    Http.Response refund(Merchant merchant, String paymentId, String idempotencyKey, long amount) {
        return http().post(
                        "/payments/" + paymentId + "/refunds",
                        merchant.auth(idempotencyKey),
                        "{\"amount\":%d}".formatted(amount));
    }

    Http.Response getRefund(Merchant merchant, String paymentId, String refundId) {
        return http().get("/payments/" + paymentId + "/refunds/" + refundId, merchant.auth());
    }

    Http.Response getPayment(Merchant merchant, String paymentId) {
        return http().get("/payments/" + paymentId, merchant.auth());
    }

    /** Polls the payment until it reaches {@code state}, for up to 10 seconds. */
    Http.Response awaitState(Merchant merchant, String paymentId, String state) {
        return await(
                () -> getPayment(merchant, paymentId),
                payment -> state.equals(payment.string("state")),
                "payment " + paymentId + " in " + state);
    }

    static <T> T await(Supplier<T> read, java.util.function.Predicate<T> done, String what) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        T value = read.get();
        while (!done.test(value)) {
            assertThat(System.nanoTime()).as("waiting for " + what + "; last: " + value).isLessThan(deadline);
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            value = read.get();
        }
        return value;
    }

    /** Where the orchestrator's simulated clock stands. */
    Instant clockNow() {
        return Instant.parse(http().get("/admin/clock").string("now"));
    }

    /** Advances the simulated clock by an ISO-8601 duration, such as {@code P8D}. */
    Http.Response advanceClock(String by) {
        return http().post("/admin/clock/advance", Map.of(), "{\"by\":\"%s\"}".formatted(by));
    }

    Http.Response setClock(Instant to) {
        return http().post("/admin/clock/set", Map.of(), "{\"to\":\"%s\"}".formatted(to));
    }

    /**
     * Sets the clock to the next Monday at 15:00 UTC, or leaves it there if it stands there
     * already: that Monday. Every test class shares the clock, so a test that asserts business
     * dates starts from a weekday it knows.
     */
    LocalDate clockToAMonday() {
        Instant now = clockNow();
        LocalDate monday = LocalDate.ofInstant(now, ZoneOffset.UTC).with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        Instant at = monday.atTime(15, 0).toInstant(ZoneOffset.UTC);
        if (at.isBefore(now)) {
            monday = monday.plusWeeks(1);
            at = at.plus(Duration.ofDays(7));
        }
        Http.Response set = setClock(at);
        assertThat(set.status()).as(set.text()).isEqualTo(200);
        return monday;
    }

    /** The payment's {@code payments} events, oldest first. */
    List<OutboxEvent> paymentEvents(String paymentId) {
        return outbox.events("payment", paymentId);
    }

    /** The merchant's {@code ledger.entries} events, oldest first. */
    List<OutboxEvent> ledgerEvents(String merchantId) {
        return outbox.events("ledger", merchantId);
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

    Http.Response postWebhook(String psp, String body, String signature) {
        return http().post("/webhooks/" + psp, Map.of("Psp-Signature", signature), body);
    }

    /** The PSP facts the inbox holds for an attempt, in the order they were stored. */
    List<JsonNode> inbox(String attemptId) {
        Http.Response response = http().get("/admin/inbox?attemptId=" + attemptId);
        assertThat(response.status()).as(response.text()).isEqualTo(200);
        return response.at("facts").valueStream().toList();
    }

    /** Each line of a {@code ledger.entries} event as {@code <side> <account type> <owner> <amount>}. */
    static List<String> lines(JsonNode entry) {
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

    /** Each stored fact as {@code <type>:<outcome>}. */
    static List<String> outcomes(List<JsonNode> stored) {
        return stored.stream().map(f -> f.path("type").asString() + ":" + f.path("outcome").asString()).toList();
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
}
