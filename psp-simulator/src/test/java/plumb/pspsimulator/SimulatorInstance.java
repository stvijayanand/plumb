package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A running simulator instance, started on a random port, and a PSP client for it that talks
 * plain HTTP. Tests see only what a PSP client sees.
 */
final class SimulatorInstance implements AutoCloseable {

    static final String SECRET = "whsec_test_only";
    /** For PSP calls: shorter than the instance's hang (2 s), so timeout scenarios time out. */
    static final Duration CLIENT_TIMEOUT = Duration.ofSeconds(1);
    /** For queries and admin calls, which never hang; generous for a cold first request. */
    static final Duration ADMIN_TIMEOUT = Duration.ofSeconds(10);
    static final Instant CLOCK_START = Instant.parse("2027-01-04T15:00:00Z"); // a Monday
    static final JsonMapper JSON = JsonMapper.builder().build();

    private static final AtomicLong IDS = new AtomicLong();
    private static SimulatorInstance shared;
    private static WebhookReceiver sharedReceiver;

    final String name;
    private final ConfigurableApplicationContext context;
    private final URI base;
    private final HttpClient http =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    /** What a PSP client sees of one call. A call that timed out has status 0 and no body. */
    record Response(int status, HttpHeaders headers, JsonNode body) {

        boolean timedOut() {
            return status == 0;
        }

        String text(String... path) {
            return at(path).asString();
        }

        long number(String... path) {
            return at(path).asLong();
        }

        JsonNode at(String... path) {
            JsonNode node = body;
            for (String p : path) {
                node = node.path(p);
            }
            return node;
        }
    }

    /**
     * The instance most tests share, PSP A, delivering webhooks to {@link #sharedReceiver()}.
     * Tests reset it before each test and use their own attempt ids.
     */
    static synchronized SimulatorInstance shared() {
        if (shared == null) {
            shared = start("psp-a", sharedReceiver().url());
        }
        return shared;
    }

    static synchronized WebhookReceiver sharedReceiver() {
        if (sharedReceiver == null) {
            sharedReceiver = WebhookReceiver.start();
        }
        return sharedReceiver;
    }

    /**
     * Starts an instance; {@code webhookUrl} may be null for one that delivers nothing, and
     * {@code moreArgs} adds or overrides settings ({@code --simulator.x=y}).
     */
    static SimulatorInstance start(String name, String webhookUrl, String... moreArgs) {
        List<String> args =
                new ArrayList<>(
                        List.of(
                                "--server.port=0",
                                "--spring.main.banner-mode=off",
                                "--simulator.name=" + name,
                                "--simulator.clock-start=" + CLOCK_START,
                                "--simulator.hang=2s",
                                "--simulator.retry-after=1s",
                                "--simulator.webhook.url=" + (webhookUrl == null ? "" : webhookUrl),
                                "--simulator.webhook.secret=" + SECRET,
                                "--simulator.webhook.max-deliveries=3",
                                "--simulator.webhook.initial-backoff=50ms",
                                "--simulator.webhook.timeout=2s"));
        args.addAll(List.of(moreArgs));
        ConfigurableApplicationContext context =
                new SpringApplicationBuilder(PspSimulatorApplication.class).run(args.toArray(String[]::new));
        return new SimulatorInstance(name, context);
    }

    private SimulatorInstance(String name, ConfigurableApplicationContext context) {
        this.name = name;
        this.context = context;
        String port = context.getEnvironment().getProperty("local.server.port");
        this.base = URI.create("http://localhost:" + port);
    }

    /** A fresh id, so a test's attempts and refunds never meet another test's. */
    static String id(String prefix) {
        return prefix + "_" + IDS.incrementAndGet();
    }

    @Override
    public void close() {
        context.close();
    }

    // ---- PSP API. Keys follow ADR 0007: <attempt id>:<operation>, <refund id>:refund. ----

    Response authorize(String attempt, long amount, String cardToken) {
        return post(
                "/v1/card/authorize",
                attempt + ":authorize",
                """
                {"attemptId":"%s","amount":%d,"currency":"USD","cardToken":"%s"}"""
                        .formatted(attempt, amount, cardToken));
    }

    Response capture(String attempt, long amount) {
        return post(
                "/v1/card/capture",
                attempt + ":capture",
                """
                {"attemptId":"%s","amount":%d,"currency":"USD"}""".formatted(attempt, amount));
    }

    /** An authorize asking for payer step-up. */
    Response authorizeWithStepUp(String attempt, long amount, String cardToken) {
        return post(
                "/v1/card/authorize",
                attempt + ":authorize",
                """
                {"attemptId":"%s","amount":%d,"currency":"USD","cardToken":"%s","authenticate":true}"""
                        .formatted(attempt, amount, cardToken));
    }

    Response voidPayment(String attempt) {
        return post("/v1/card/void", attempt + ":void", "{\"attemptId\":\"%s\"}".formatted(attempt));
    }

    Response submit(String attempt, long amount, String bankAccountToken) {
        return post(
                "/v1/ach/submit",
                attempt + ":submit",
                """
                {"attemptId":"%s","amount":%d,"currency":"USD","bankAccountToken":"%s"}"""
                        .formatted(attempt, amount, bankAccountToken));
    }

    Response cancel(String attempt) {
        return post("/v1/ach/cancel", attempt + ":cancel", "{\"attemptId\":\"%s\"}".formatted(attempt));
    }

    Response refund(String refundId, String attempt, long amount) {
        return post(
                "/v1/refunds",
                refundId + ":refund",
                """
                {"refundId":"%s","attemptId":"%s","amount":%d,"currency":"USD"}"""
                        .formatted(refundId, attempt, amount));
    }

    /** A status query is a PSP call: it has the short client timeout. */
    Response payment(String attempt) {
        return send(HttpRequest.newBuilder(base.resolve("/v1/payments/" + attempt)).timeout(CLIENT_TIMEOUT).GET());
    }

    Response refundStatus(String refundId) {
        return send(HttpRequest.newBuilder(base.resolve("/v1/refunds/" + refundId)).timeout(CLIENT_TIMEOUT).GET());
    }

    // ---- Admin API. ----

    Response clock() {
        return get("/admin/clock");
    }

    Response advance(String isoDuration) {
        return admin("/admin/clock/advance", "{\"by\":\"%s\"}".formatted(isoDuration));
    }

    Response setClock(Instant to) {
        return admin("/admin/clock/set", "{\"to\":\"%s\"}".formatted(to));
    }

    Response push(Instant to) {
        return admin("/admin/clock/push", "{\"to\":\"%s\"}".formatted(to));
    }

    Response stepUp(String attempt, String outcome) {
        return admin("/admin/payments/" + attempt + "/step-up", "{\"outcome\":\"%s\"}".formatted(outcome));
    }

    Response setChaos(String profileJson) {
        return send(postRequest("/admin/chaos", profileJson)
                .method("PUT", HttpRequest.BodyPublishers.ofString(profileJson))
                .timeout(ADMIN_TIMEOUT));
    }

    Response clearChaos() {
        return send(HttpRequest.newBuilder(base.resolve("/admin/chaos")).timeout(ADMIN_TIMEOUT).DELETE());
    }

    void reset() {
        assertThat(admin("/admin/reset", "").status()).isEqualTo(200);
    }

    /** The recorded facts for one attempt, in fact order. */
    List<JsonNode> facts(String attempt) {
        return factsAt("/admin/facts", attempt);
    }

    List<JsonNode> undeliveredFacts(String attempt) {
        return factsAt("/admin/facts/undelivered", attempt);
    }

    private List<JsonNode> factsAt(String path, String attempt) {
        List<JsonNode> facts = new ArrayList<>();
        for (JsonNode recorded : get(path).body().path("facts")) {
            if (attempt.equals(recorded.path("fact").path("attemptId").asString())) {
                facts.add(recorded);
            }
        }
        return facts;
    }

    // ---- HTTP. ----

    /** A PSP call, with the short client timeout. */
    Response post(String path, String idempotencyKey, String json) {
        HttpRequest.Builder request = postRequest(path, json).timeout(CLIENT_TIMEOUT);
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return send(request);
    }

    private Response admin(String path, String json) {
        return send(postRequest(path, json).timeout(ADMIN_TIMEOUT));
    }

    Response get(String path) {
        return send(HttpRequest.newBuilder(base.resolve(path)).timeout(ADMIN_TIMEOUT).GET());
    }

    private HttpRequest.Builder postRequest(String path, String json) {
        return HttpRequest.newBuilder(base.resolve(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
    }

    private Response send(HttpRequest.Builder request) {
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode body = response.body().isEmpty() ? JSON.missingNode() : JSON.readTree(response.body());
            return new Response(response.statusCode(), response.headers(), body);
        } catch (HttpTimeoutException e) {
            return new Response(0, HttpHeaders.of(java.util.Map.of(), (a, b) -> true), JSON.missingNode());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
