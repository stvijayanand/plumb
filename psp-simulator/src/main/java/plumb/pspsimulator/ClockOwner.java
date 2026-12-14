package plumb.pspsimulator;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * The instance's side of ADR 0015: when another process owns simulated time, the instance asks
 * the owner for the time when it starts (and after a reset), retrying until the owner answers.
 * After that the owner pushes each advance ({@code POST /admin/clock/push}).
 */
@Component
final class ClockOwner implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ClockOwner.class);

    private final SimulatorProperties properties;
    private final Psp psp;
    private final JsonMapper json;
    private final HttpClient http =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    private volatile boolean closed;

    ClockOwner(SimulatorProperties properties, Psp psp, JsonMapper json) {
        this.properties = properties;
        this.psp = psp;
        this.json = json;
    }

    @EventListener(ApplicationReadyEvent.class)
    void onStart() {
        pullInBackground();
    }

    /** With an owner configured, takes the owner's time on a background thread; else nothing. */
    void pullInBackground() {
        if (properties.clockOwned()) {
            Thread.ofVirtual().name("clock-owner-pull").start(this::pullUntilAnswered);
        }
    }

    private void pullUntilAnswered() {
        while (!closed) {
            try {
                psp.push(ownerNow());
                return;
            } catch (IOException | RuntimeException e) {
                log.warn("Clock owner {} didn't answer ({}); retrying", properties.clockOwnerUrl(), e.toString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                Thread.sleep(properties.clockOwnerRetry());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private Instant ownerNow() throws IOException, InterruptedException {
        HttpRequest request =
                HttpRequest.newBuilder(URI.create(properties.clockOwnerUrl())).timeout(Duration.ofSeconds(5)).GET().build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("status " + response.statusCode());
        }
        return Instant.parse(json.readTree(response.body()).path("now").asString());
    }

    @Override
    public void close() {
        closed = true;
    }
}
