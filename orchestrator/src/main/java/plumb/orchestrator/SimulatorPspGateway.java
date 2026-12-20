package plumb.orchestrator;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link PspGateway} over the PSP simulator's HTTP API (psp-simulator/README.md), for PSP A and
 * PSP B. Each answer maps onto exactly one result; no answer within the PSP timeout is {@link
 * PspResult.Unknown}.
 */
@Component
class SimulatorPspGateway implements PspGateway {

    private static final Logger log = LoggerFactory.getLogger(SimulatorPspGateway.class);

    private final OrchestratorProperties properties;
    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(2))
                    .build();

    SimulatorPspGateway(OrchestratorProperties properties) {
        this.properties = properties;
    }

    @Override
    public PspResult authorize(
            String psp, String attemptId, long amount, String cardToken, boolean authenticate) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("attemptId", attemptId);
        body.put("amount", amount);
        body.put("currency", "USD");
        body.put("cardToken", cardToken);
        if (authenticate) {
            body.put("authenticate", true);
        }
        return post(psp, "/v1/card/authorize", PspKey.of(attemptId, "authorize"), body);
    }

    @Override
    public PspResult capture(String psp, String attemptId, long amount) {
        return post(
                psp,
                "/v1/card/capture",
                PspKey.of(attemptId, "capture"),
                Map.of("attemptId", attemptId, "amount", amount, "currency", "USD"));
    }

    @Override
    public PspResult voidAuthorization(String psp, String attemptId) {
        return post(psp, "/v1/card/void", PspKey.of(attemptId, "void"), Map.of("attemptId", attemptId));
    }

    @Override
    public PspResult submitAch(String psp, String attemptId, long amount, String bankAccountToken) {
        return post(
                psp,
                "/v1/ach/submit",
                PspKey.of(attemptId, "submit"),
                Map.of(
                        "attemptId", attemptId,
                        "amount", amount,
                        "currency", "USD",
                        "bankAccountToken", bankAccountToken));
    }

    @Override
    public PspResult cancelAch(String psp, String attemptId) {
        return post(psp, "/v1/ach/cancel", PspKey.of(attemptId, "cancel"), Map.of("attemptId", attemptId));
    }

    @Override
    public PspResult refund(String psp, String refundId, String attemptId, long amount) {
        return post(
                psp,
                "/v1/refunds",
                PspKey.refund(refundId),
                Map.of("refundId", refundId, "attemptId", attemptId, "amount", amount, "currency", "USD"));
    }

    @Override
    public PspResult queryRefund(String psp, String refundId) {
        HttpRequest request =
                HttpRequest.newBuilder(properties.psp(psp).url().resolve("/v1/refunds/" + refundId))
                        .timeout(properties.pspTimeout())
                        .GET()
                        .build();
        return send(psp, request, response -> found(response, "refund"));
    }

    @Override
    public PspResult queryPayment(String psp, String attemptId) {
        HttpRequest request =
                HttpRequest.newBuilder(properties.psp(psp).url().resolve("/v1/payments/" + attemptId))
                        .timeout(properties.pspTimeout())
                        .GET()
                        .build();
        return send(psp, request, response -> found(response, "payment"));
    }

    /**
     * A query's answer: {@link PspResult.Found} with the state of the {@code subject} it found and
     * its facts so far.
     */
    private PspResult found(HttpResponse<String> response, String subject) {
        if (response.statusCode() == 200) {
            JsonNode body = json.readTree(response.body());
            String state = body.path(subject).path("state").asString("");
            if (state.isBlank()) {
                throw new IllegalArgumentException("the " + subject + " has no state");
            }
            List<PspFact> facts = new ArrayList<>();
            for (JsonNode fact : body.path("facts")) {
                facts.add(fact(fact));
            }
            return new PspResult.Found(state, facts);
        }
        return result(response);
    }

    private PspResult post(String psp, String path, PspKey key, Map<String, Object> body) {
        HttpRequest request =
                HttpRequest.newBuilder(properties.psp(psp).url().resolve(path))
                        .timeout(properties.pspTimeout())
                        .header("Content-Type", "application/json")
                        .header("Idempotency-Key", key.value())
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build();
        return send(psp, request, this::result);
    }

    private PspResult send(
            String psp, HttpRequest request, Function<HttpResponse<String>, PspResult> read) {
        String path = request.uri().getPath();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            return new PspResult.Unknown("no answer within " + properties.pspTimeout());
        } catch (IOException e) {
            return new PspResult.Unknown(e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new PspResult.Unknown("interrupted");
        }
        try {
            return read.apply(response);
        } catch (JacksonException | IllegalArgumentException | DateTimeException | NullPointerException e) {
            log.warn("Unreadable answer from {} {}: {} {}", psp, path, response.statusCode(), response.body());
            return new PspResult.Unknown("unreadable answer: " + e);
        }
    }

    private PspResult result(HttpResponse<String> response) {
        JsonNode body = response.body().isEmpty() ? json.missingNode() : json.readTree(response.body());
        String error = body.path("error").asString("");
        return switch (response.statusCode()) {
            case 200 -> new PspResult.Completed(fact(body.path("fact")));
            case 202 ->
                    body.has("nextAction")
                            ? new PspResult.ActionRequired(body.path("nextAction").asString())
                            : new PspResult.Pending(fact(body.path("fact")));
            case 402 ->
                    new PspResult.Declined(
                            "soft".equals(body.path("decline").asString()),
                            body.path("pspCode").asString(null));
            case 400, 409 -> new PspResult.Rejected(body.path("reason").asString(error));
            case 404 ->
                    "no_record".equals(error)
                            ? new PspResult.NoRecord()
                            : new PspResult.Unknown("404 " + response.body());
            case 429 ->
                    new PspResult.NotExecutedRetry(
                            Duration.ofSeconds(
                                    response.headers()
                                            .firstValueAsLong("Retry-After")
                                            .orElse(1)));
            default -> new PspResult.Unknown(response.statusCode() + " " + response.body());
        };
    }

    /**
     * A PSP fact as the simulator writes it, in an answer or a webhook's body.
     *
     * @throws IllegalArgumentException if it isn't one
     */
    static PspFact fact(JsonNode fact) {
        if (!fact.isObject()) {
            throw new IllegalArgumentException("no fact");
        }
        for (String required : new String[] {"psp", "eventId", "type", "attemptId", "occurredAt"}) {
            if (!fact.path(required).isString() || fact.path(required).asString().isBlank()) {
                throw new IllegalArgumentException("the fact has no " + required);
            }
        }
        return new PspFact(
                fact.path("psp").asString(),
                fact.path("eventId").asString(),
                fact.path("type").asString(),
                fact.path("attemptId").asString(),
                fact.path("pspReference").asString(null),
                fact.path("amount").asLong(),
                Instant.parse(fact.path("occurredAt").asString()),
                fact.path("pspCode").asString(null),
                fact.path("returnCategory").asString(null),
                fact.path("refundId").asString(null));
    }
}
