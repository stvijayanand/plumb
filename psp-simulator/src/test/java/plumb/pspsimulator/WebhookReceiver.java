package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.BooleanSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.JsonNode;

/**
 * A webhook receiver started by the test: it records every delivery it gets and answers 2xx, or
 * 500 while told to fail.
 */
final class WebhookReceiver implements AutoCloseable {

    /** One POST the receiver got, acknowledged or not. */
    record Delivery(String body, String signature, boolean acknowledged) {

        JsonNode fact() {
            return SimulatorInstance.JSON.readTree(body);
        }

        String type() {
            return fact().path("type").asString();
        }

        String eventId() {
            return fact().path("eventId").asString();
        }

        /** Checks the signature as a PSP client would: HMAC-SHA256 of "<t>.<body>". */
        boolean verifiesWith(String secret) {
            String timestamp = null;
            String v1 = null;
            for (String part : signature.split(",")) {
                if (part.startsWith("t=")) {
                    timestamp = part.substring(2);
                } else if (part.startsWith("v1=")) {
                    v1 = part.substring(3);
                }
            }
            if (timestamp == null || v1 == null) {
                return false;
            }
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                byte[] expected = mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(expected).equals(v1);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private final HttpServer server;
    private final List<Delivery> deliveries = new ArrayList<>();
    private int failuresLeft;
    private boolean failAll;

    static WebhookReceiver start() {
        try {
            return new WebhookReceiver(HttpServer.create(new InetSocketAddress("localhost", 0), 0));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private WebhookReceiver(HttpServer server) {
        this.server = server;
        server.createContext(
                "/webhooks",
                exchange -> {
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    String signature = exchange.getRequestHeaders().getFirst("Psp-Signature");
                    boolean acknowledge;
                    synchronized (this) {
                        acknowledge = !failAll && failuresLeft == 0;
                        if (failuresLeft > 0) {
                            failuresLeft--;
                        }
                        deliveries.add(new Delivery(body, signature, acknowledge));
                    }
                    exchange.sendResponseHeaders(acknowledge ? 204 : 500, -1);
                    exchange.close();
                });
        server.start();
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort() + "/webhooks";
    }

    /** Answers 500 to the next {@code n} deliveries. */
    synchronized void failNext(int n) {
        failuresLeft = n;
    }

    synchronized void failAll(boolean fail) {
        failAll = fail;
    }

    /** Back to acknowledging everything. Earlier deliveries are kept; tests filter by attempt. */
    synchronized void acknowledgeAll() {
        failuresLeft = 0;
        failAll = false;
    }

    /** Every delivery for {@code attempt}, in the order received. */
    synchronized List<Delivery> deliveriesFor(String attempt) {
        return deliveries.stream()
                .filter(d -> attempt.equals(d.fact().path("attemptId").asString()))
                .toList();
    }

    /** Waits until {@code count} acknowledged deliveries for {@code attempt} have arrived. */
    List<Delivery> awaitAcknowledged(String attempt, int count) {
        await(() -> acknowledged(attempt).size() >= count, "%d deliveries for %s".formatted(count, attempt));
        return acknowledged(attempt);
    }

    private List<Delivery> acknowledged(String attempt) {
        return deliveriesFor(attempt).stream().filter(Delivery::acknowledged).toList();
    }

    /** Polls {@code condition} for up to 5 seconds. */
    static void await(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("waiting for " + what).isLessThan(deadline);
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
