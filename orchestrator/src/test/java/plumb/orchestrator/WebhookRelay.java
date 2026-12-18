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
import java.util.concurrent.Executors;

/**
 * Where PSP A and PSP B deliver their webhooks in tests. The simulators start once per JVM, but
 * each application context the tests start listens on a port of its own, so the simulators POST
 * here and this forwards each delivery, path, signature and body unchanged, to the orchestrator
 * that is running now, and answers with its status. With none running it answers 503, and the
 * simulator retries as it would against a receiver that is down.
 */
final class WebhookRelay {

    static final WebhookRelay INSTANCE = new WebhookRelay();

    private final HttpServer server;
    private final HttpClient http =
            HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(2))
                    .build();
    private volatile URI target;

    private WebhookRelay() {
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

    /** Forwards from now on to the orchestrator at {@code orchestrator}. */
    void forwardTo(URI orchestrator) {
        target = orchestrator;
    }

    private void forward(HttpExchange exchange) throws IOException {
        try (exchange;
                InputStream in = exchange.getRequestBody()) {
            byte[] body = in.readAllBytes();
            URI to = target;
            int status;
            if (to == null) {
                status = 503;
            } else {
                HttpRequest.Builder request =
                        HttpRequest.newBuilder(to.resolve(exchange.getRequestURI().getPath()))
                                .timeout(Duration.ofSeconds(10))
                                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
                String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
                if (contentType != null) {
                    request.header("Content-Type", contentType);
                }
                String signature = exchange.getRequestHeaders().getFirst(WebhookApi.SIGNATURE_HEADER);
                if (signature != null) {
                    request.header(WebhookApi.SIGNATURE_HEADER, signature);
                }
                try {
                    status = http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
                } catch (IOException e) {
                    status = 503;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    status = 503;
                }
            }
            // No body; closing the exchange ends the response.
            exchange.sendResponseHeaders(status, -1);
        }
    }
}
