package plumb.orchestrator;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The risk service over HTTP ({@code POST /v1/decisions}, schemas/risk). A 200 whose body validates
 * against the reply schema and names the attempt asked about is a decision; anything else (another
 * status, a malformed body, a reply for another attempt) is no decision, which {@link RiskCheck}
 * meets with the fallback ({@code RISK_ERROR}). The request timeout is the risk deadline, and the
 * connection is kept alive between calls.
 */
@Component
@ConditionalOnProperty(name = "plumb.orchestrator.risk.client", havingValue = "http", matchIfMissing = true)
class HttpRiskClient implements RiskClient {

    private static final Logger log = LoggerFactory.getLogger(HttpRiskClient.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http;
    private final URI endpoint;
    private final java.time.Duration deadline;
    private final Schema replySchema;

    @Autowired
    HttpRiskClient(OrchestratorProperties properties) {
        this(properties.risk().url(), properties.risk().deadline());
    }

    HttpRiskClient(URI url, java.time.Duration deadline) {
        this.deadline = deadline;
        String base = url.toString();
        this.endpoint = URI.create((base.endsWith("/") ? base : base + "/") + "v1/decisions");
        this.http =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(deadline)
                        .build();
        this.replySchema = schema("decision.reply.v1.schema.json");
    }

    @Override
    public Optional<RiskReply> decide(RiskRequest request) {
        HttpResponse<String> response;
        try {
            response =
                    http.send(
                            HttpRequest.newBuilder(endpoint)
                                    .timeout(deadline)
                                    .header("Content-Type", "application/json")
                                    .POST(HttpRequest.BodyPublishers.ofString(body(request)))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            // Includes a timeout: no answer within the deadline.
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted asking risk about attempt " + request.attemptId(), e);
        }
        if (response.statusCode() != 200) {
            log.warn("Risk service answered {} for attempt {}", response.statusCode(), request.attemptId());
            return Optional.empty();
        }
        return reply(request, response.body());
    }

    /** What is sent, in the shape of the request schema; payer and payment_method only when the merchant sent them. */
    static String body(RiskRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("attempt_id", request.attemptId().toString());
        body.put("payment_id", request.paymentId().toString());
        body.put("merchant_id", request.merchantId());
        body.put("attempt_number", request.attemptNumber());
        body.put("method", request.method().wireName());
        body.put("amount_cents", request.amount());
        body.put("psp_token", request.pspToken());
        if (request.payer() != null) {
            body.put("payer", request.payer());
        }
        if (request.paymentMethod() != null) {
            body.put("payment_method", request.paymentMethod());
        }
        return JSON.writeValueAsString(body);
    }

    /** The decision in a 200's body, if it is one for this attempt. */
    private Optional<RiskReply> reply(RiskRequest request, String body) {
        JsonNode json;
        try {
            json = JSON.readTree(body);
        } catch (RuntimeException e) {
            log.warn("Risk reply for attempt {} is not JSON", request.attemptId());
            return Optional.empty();
        }
        List<Error> errors = replySchema.validate(json);
        if (!errors.isEmpty()) {
            log.warn("Risk reply for attempt {} breaks its schema: {}", request.attemptId(), errors);
            return Optional.empty();
        }
        if (!request.attemptId().toString().equalsIgnoreCase(json.path("attempt_id").asString())) {
            log.warn("Risk reply for attempt {} names another attempt", request.attemptId());
            return Optional.empty();
        }
        List<String> codes = new ArrayList<>();
        json.path("reason_codes").forEach(c -> codes.add(c.asString()));
        return Optional.of(
                new RiskReply(
                        RiskDecision.valueOf(json.path("decision").asString().toUpperCase()),
                        json.path("rule_set").asString(),
                        List.copyOf(codes)));
    }

    /** A schema of schemas/risk, from the classpath. */
    static Schema schema(String file) {
        SchemaRegistry registry =
                SchemaRegistry.withDefaultDialect(
                        SpecificationVersion.DRAFT_2020_12,
                        builder ->
                                builder.schemaRegistryConfig(
                                        SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build()));
        try (InputStream in = new ClassPathResource("risk-schemas/" + file).getInputStream()) {
            return registry.getSchema(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @PreDestroy
    void close() {
        http.close();
    }
}
