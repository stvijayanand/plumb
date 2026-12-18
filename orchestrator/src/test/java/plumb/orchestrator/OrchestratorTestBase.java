package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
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
import plumb.testsupport.PlumbPostgres;

/**
 * The orchestrator as its clients see it: the application on a random port, against the shared
 * Postgres container and PSP A and PSP B running in the test JVM. Tests call the payment API and
 * the admin API over HTTP, and read results back through {@code GET} endpoints, the ledger's
 * query interface and the outbox's query for tests: never the orchestrator's tables.
 *
 * <p>Failures are injected from outside the API, never read back through it: the risk stub is
 * scripted per merchant ({@link ScriptedRiskClient}), a Postgres stall is a row lock held on a
 * connection of the test's own ({@link DatabaseStall}), the idempotency record purge runs at a
 * time the test gives, and the capture worker can be paused, as if it were down (failure-mode row
 * 24), so a payment stays <i>authorized</i>; a race test runs one of its passes against a request.
 * Only one application context runs a capture worker at a time: a test class with a context of
 * its own closes it after itself ({@code @DirtiesContext}).
 */
@SpringBootTest(
        classes = OrchestratorApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "plumb.orchestrator.capture-worker.interval=50ms",
            "plumb.orchestrator.inbox-worker.interval=50ms",
            "plumb.orchestrator.psp-timeout=5s"
        })
abstract class OrchestratorTestBase {

    @DynamicPropertySource
    static void dependencies(DynamicPropertyRegistry registry) {
        PlumbPostgres.registerProperties(registry);
        registry.add("plumb.orchestrator.clock-start", Simulators.CLOCK_START::toString);
        registry.add("plumb.orchestrator.psps.psp-a.url", Simulators.PSP_A.url()::toString);
        registry.add("plumb.orchestrator.psps.psp-b.url", Simulators.PSP_B.url()::toString);
        registry.add("plumb.orchestrator.psps.psp-a.webhook-secret", () -> Simulators.secret("psp-a"));
        registry.add("plumb.orchestrator.psps.psp-b.webhook-secret", () -> Simulators.secret("psp-b"));
    }

    /** The simulators' webhooks go to this test's orchestrator. */
    @BeforeEach
    void receiveWebhooks() {
        WebhookRelay.INSTANCE.forwardTo(URI.create("http://localhost:" + port));
    }

    @LocalServerPort int port;
    @Autowired Ledger ledger;
    @Autowired Outbox outbox;
    @Autowired TransactionTemplate transactions;
    @Autowired ScriptedRiskClient risk;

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

    Http.Response createPayment(Merchant merchant, String idempotencyKey, String body) {
        return http().post("/payments", merchant.auth(idempotencyKey), body);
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

    /** The payment's {@code payments} events, oldest first. */
    List<OutboxEvent> paymentEvents(String paymentId) {
        return outbox.events("payment", paymentId);
    }

    /** The merchant's {@code ledger.entries} events, oldest first. */
    List<OutboxEvent> ledgerEvents(String merchantId) {
        return outbox.events("ledger", merchantId);
    }
}
