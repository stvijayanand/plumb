package plumb.orchestrator;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Where PSP A and PSP B reach the orchestrator in tests: their webhooks, and their clock owner's
 * {@code GET /admin/clock} (ADR 0015). The simulators start once per JVM, but each application
 * context the tests start listens on a port of its own, so the simulators call here and this
 * forwards each request, method, path, signature and body unchanged, to the orchestrator that is
 * running now, and answers with its status and body. With none running it answers 503, and the
 * simulator retries as it would against an orchestrator that is down.
 *
 * <p>It notes every webhook the orchestrator acknowledged, in the order they came, so a test can
 * see what the network did to them: a fact delivered twice, or after a later one.
 */
final class OrchestratorRelay {

    static final OrchestratorRelay INSTANCE = new OrchestratorRelay();

    private final HttpServer server;
    private final HttpClient http =
            HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(2))
                    .build();
    /** A webhook the orchestrator acknowledged: the fact's PSP, event id and attempt. */
    record Delivery(String psp, String eventId, String attemptId) {}

    private final List<Delivery> deliveries = new CopyOnWriteArrayList<>();
    private volatile URI target;
    private volatile Duration webhookDelay = Duration.ZERO;

    private OrchestratorRelay() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", this::forward);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    /** The URL a simulator delivers {@code psp}'s webhooks to. */
    String webhookUrl(String psp) {
        return "http://localhost:" + server.getAddress().getPort() + "/webhooks/" + psp;
    }

    /** The clock owner's URL a simulator pulls the time from when it starts. */
    String clockUrl() {
        return "http://localhost:" + server.getAddress().getPort() + "/admin/clock";
    }

    /** Forwards from now on to the orchestrator at {@code orchestrator}. */
    void forwardTo(URI orchestrator) {
        target = orchestrator;
    }

    /** Holds each webhook this long before forwarding it, as a slow network would; zero turns it off. */
    void delayWebhooks(Duration delay) {
        webhookDelay = delay;
    }

    /** Every webhook acknowledged for the attempt, in the order they came. */
    List<Delivery> deliveries(String attemptId) {
        return deliveries.stream().filter(d -> d.attemptId().equals(attemptId)).toList();
    }

    private void forward(HttpExchange exchange) throws IOException {
        try (exchange;
                InputStream in = exchange.getRequestBody()) {
            byte[] body = in.readAllBytes();
            if (exchange.getRequestURI().getPath().startsWith("/webhooks/") && !webhookDelay.isZero()) {
                try {
                    Thread.sleep(webhookDelay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            URI to = target;
            int status;
            byte[] answer = new byte[0];
            if (to == null) {
                status = 503;
            } else {
                HttpRequest.Builder request =
                        HttpRequest.newBuilder(to.resolve(exchange.getRequestURI().getPath()))
                                .timeout(Duration.ofSeconds(10))
                                .method(
                                        exchange.getRequestMethod(),
                                        "GET".equals(exchange.getRequestMethod())
                                                ? HttpRequest.BodyPublishers.noBody()
                                                : HttpRequest.BodyPublishers.ofByteArray(body));
                String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
                if (contentType != null) {
                    request.header("Content-Type", contentType);
                }
                String signature = exchange.getRequestHeaders().getFirst(WebhookApi.SIGNATURE_HEADER);
                if (signature != null) {
                    request.header(WebhookApi.SIGNATURE_HEADER, signature);
                }
                try {
                    HttpResponse<byte[]> response =
                            http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                    status = response.statusCode();
                    answer = response.body();
                    if (status / 100 == 2 && exchange.getRequestURI().getPath().startsWith("/webhooks/")) {
                        noteDelivery(body);
                    }
                    response.headers()
                            .firstValue("Content-Type")
                            .ifPresent(type -> exchange.getResponseHeaders().set("Content-Type", type));
                } catch (IOException e) {
                    status = 503;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    status = 503;
                }
            }
            exchange.sendResponseHeaders(status, answer.length == 0 ? -1 : answer.length);
            exchange.getResponseBody().write(answer);
        }
    }

    private void noteDelivery(byte[] body) {
        try {
            JsonNode fact = Http.JSON.readTree(body);
            deliveries.add(
                    new Delivery(
                            fact.path("psp").asString(),
                            fact.path("eventId").asString(),
                            fact.path("attemptId").asString()));
        } catch (JacksonException e) {
            // Not a fact: the orchestrator answered it all the same; nothing to note.
        }
    }
}
