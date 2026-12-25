package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import com.networknt.schema.Schema;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The HTTP risk client against a local HTTP server standing in for the risk service (#148): only a
 * valid 200 for the attempt asked about is a decision; every other answer, and silence past the
 * deadline, is none (the fallback applies).
 */
class HttpRiskClientTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final Path SCHEMAS = Path.of("..", "schemas", "risk");
    static final Duration DEADLINE = Duration.ofMillis(500);

    HttpServer server;
    HttpRiskClient client;
    final List<String> received = new CopyOnWriteArrayList<>();
    volatile Function<RiskClient.RiskRequest, Answer> answer;

    record Answer(int status, String body, Duration delay) {
        Answer(int status, String body) {
            this(status, body, Duration.ZERO);
        }
    }

    RiskClient.RiskRequest request = new RiskClient.RiskRequest(
            UUID.randomUUID(), UUID.randomUUID(), "merchant-1", 1, Method.CARD, 25_000, "card_ok");

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext(
                "/v1/decisions",
                exchange -> {
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    received.add(body);
                    UUID asked = UUID.fromString(JSON.readTree(body).path("attempt_id").asString());
                    Answer a =
                            answer.apply(
                                    new RiskClient.RiskRequest(asked, request.paymentId(), "m", 1, Method.CARD, 1, "t"));
                    try {
                        Thread.sleep(a.delay().toMillis());
                        byte[] bytes = a.body().getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().add("Content-Type", "application/json");
                        exchange.sendResponseHeaders(a.status(), bytes.length);
                        exchange.getResponseBody().write(bytes);
                    } catch (IOException | InterruptedException e) {
                        // The client gave up.
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        client = new HttpRiskClient(URI.create("http://localhost:" + server.getAddress().getPort()), DEADLINE);
    }

    @AfterEach
    void stop() {
        server.stop(0);
        client.close();
    }

    String reply(UUID attemptId, String decision, String reasonCodes) {
        return """
                {"attempt_id": "%s", "decision": "%s", "rule_set": "rules-v1", "reason_codes": %s,
                 "decided_at": "2026-01-05T10:15:30.123456+00:00"}"""
                .formatted(attemptId, decision, reasonCodes);
    }

    @Test
    void aValidReplyIsADecision() {
        answer = r -> new Answer(200, reply(r.attemptId(), "step_up", "[\"GEO_MISMATCH\"]"));

        Optional<RiskClient.RiskReply> decision = client.decide(request);

        assertThat(decision)
                .contains(new RiskClient.RiskReply(RiskDecision.STEP_UP, "rules-v1", List.of("GEO_MISMATCH")));
    }

    @Test
    void anUnavailableServiceIsNoDecision() {
        answer = r -> new Answer(503, "{\"detail\": \"decision log unavailable\"}");

        assertThat(client.decide(request)).isEmpty();
    }

    @Test
    void aClientErrorIsNoDecision() {
        answer = r -> new Answer(422, "{\"detail\": []}");

        assertThat(client.decide(request)).isEmpty();
    }

    @Test
    void aMalformedBodyIsNoDecision() {
        for (String body : List.of("not json", "{}", "{\"attempt_id\": \"" + request.attemptId() + "\", \"decision\": \"maybe\"}")) {
            answer = r -> new Answer(200, body);
            assertThat(client.decide(request)).as(body).isEmpty();
        }
    }

    @Test
    void aReplyForAnotherAttemptIsNoDecision() {
        answer = r -> new Answer(200, reply(UUID.randomUUID(), "approve", "[]"));

        assertThat(client.decide(request)).isEmpty();
    }

    @Test
    void aHangPastTheDeadlineFails() {
        answer = r -> new Answer(200, reply(r.attemptId(), "approve", "[]"), DEADLINE.multipliedBy(4));
        long started = System.nanoTime();

        // The call throws, which RiskCheck meets with the fallback (RISK_ERROR).
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.decide(request)).isNotNull();

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(DEADLINE.multipliedBy(3));
    }

    @Test
    void whatItSendsValidatesAgainstTheSharedRequestSchema() throws IOException {
        answer = r -> new Answer(200, reply(r.attemptId(), "approve", "[]"));
        client.decide(request);
        client.decide(
                new RiskClient.RiskRequest(UUID.randomUUID(), UUID.randomUUID(), "m", 3, Method.ACH, 1, "bank_ok"));

        Schema schema = HttpRiskClient.schema("decision.request.v1.schema.json");
        assertThat(received).hasSize(2);
        for (String body : received) {
            assertThat(schema.validate(JSON.readTree(body))).as(body).isEmpty();
        }
        JsonNode first = JSON.readTree(received.getFirst());
        assertThat(first.path("attempt_id").asString()).isEqualTo(request.attemptId().toString());
        assertThat(first.path("method").asString()).isEqualTo("card");
        assertThat(first.path("amount_cents").asLong()).isEqualTo(25_000);
    }

    @Test
    void payerAndPaymentMethodAreSentInTheSchemasShape() throws IOException {
        answer = r -> new Answer(200, reply(r.attemptId(), "approve", "[]"));
        client.decide(
                new RiskClient.RiskRequest(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "m",
                        2,
                        Method.CARD,
                        1_000,
                        "card_ok",
                        new PayerContext.Payer("acct-9", "US", "2001:db8::1"),
                        new PayerContext.PaymentMethod("fp-1", "GB")));

        JsonNode sent = JSON.readTree(received.getFirst());
        assertThat(HttpRiskClient.schema("decision.request.v1.schema.json").validate(sent)).isEmpty();
        assertThat(sent.path("attempt_number").asInt()).isEqualTo(2);
        assertThat(sent.path("psp_token").asString()).isEqualTo("card_ok");
        assertThat(sent.path("payer").path("reference").asString()).isEqualTo("acct-9");
        assertThat(sent.path("payer").path("country").asString()).isEqualTo("US");
        assertThat(sent.path("payer").path("ip").asString()).isEqualTo("2001:db8::1");
        assertThat(sent.path("payment_method").path("fingerprint").asString()).isEqualTo("fp-1");
        assertThat(sent.path("payment_method").path("country").asString()).isEqualTo("GB");
    }

    @Test
    void theSchemasExampleRepliesParse() throws IOException {
        JsonNode schema = JSON.readTree(Files.readString(SCHEMAS.resolve("decision.reply.v1.schema.json")));
        assertThat(schema.path("examples")).isNotEmpty();
        for (JsonNode example : schema.path("examples")) {
            UUID attemptId = UUID.fromString(example.path("attempt_id").asString());
            RiskClient.RiskRequest asked =
                    new RiskClient.RiskRequest(attemptId, UUID.randomUUID(), "m", 1, Method.CARD, 1, "t");
            answer = r -> new Answer(200, example.toString());

            assertThat(client.decide(asked)).as(example.toString()).isPresent();
        }
    }
}
