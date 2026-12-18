package plumb.orchestrator;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pushes simulated time to every configured PSP simulator (ADR 0015): {@code POST
 * /admin/clock/push} with {@code {"to": ...}}, retried until the simulator acknowledges it. The
 * acknowledgement lists the PSP facts the move emitted, which reach the orchestrator by webhook.
 *
 * <p>A push waits for each simulator's acknowledgement for {@code push-patience} at most, so one
 * simulator down never stops time for the rest. A push not acknowledged by then goes on being
 * retried in the background, until it is acknowledged or a later push to the same simulator takes
 * over; a simulator that restarts meanwhile takes the time from its startup pull.
 */
@Component
class ClockPushes implements AutoCloseable {

    /** The facts a simulator reported emitting for a push, by event id. */
    record Acknowledged(String psp, List<String> emittedEventIds) {}

    private static final Logger log = LoggerFactory.getLogger(ClockPushes.class);

    private final OrchestratorProperties properties;
    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(2))
                    .build();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    /** The latest time pushed to each simulator: an older push still being retried gives up. */
    private final Map<String, Instant> latest = new ConcurrentHashMap<>();

    private volatile boolean closed;

    ClockPushes(OrchestratorProperties properties) {
        this.properties = properties;
    }

    /**
     * Pushes {@code to} to every PSP simulator and waits for their acknowledgements, for {@code
     * push-patience} at most: those that came, in the order the PSPs are configured.
     */
    List<Acknowledged> push(Instant to) {
        Map<String, CompletableFuture<Optional<Acknowledged>>> pushes = new LinkedHashMap<>();
        for (String psp : properties.psps().keySet()) {
            latest.merge(psp, to, (a, b) -> a.isAfter(b) ? a : b);
            pushes.put(psp, CompletableFuture.supplyAsync(() -> pushUntilAcknowledged(psp, to), threads));
        }
        long deadline = System.nanoTime() + properties.clock().pushPatience().toNanos();
        List<Acknowledged> acknowledged = new ArrayList<>();
        for (Map.Entry<String, CompletableFuture<Optional<Acknowledged>>> push : pushes.entrySet()) {
            try {
                push.getValue()
                        .get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
                        .ifPresent(acknowledged::add);
            } catch (TimeoutException e) {
                log.warn(
                        "{} hasn't acknowledged the clock at {} within {}; going on without it, still retrying",
                        push.getKey(),
                        to,
                        properties.clock().pushPatience());
            } catch (ExecutionException e) {
                log.error("Pushing the clock to {} failed", push.getKey(), e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while pushing the clock", e);
            }
        }
        return acknowledged;
    }

    /** Empty if a later push took over first, or the orchestrator is stopping. */
    private Optional<Acknowledged> pushUntilAcknowledged(String psp, Instant to) {
        while (!closed && !latest.get(psp).isAfter(to)) {
            try {
                Optional<Acknowledged> acknowledged = pushOnce(psp, to);
                if (acknowledged.isPresent()) {
                    return acknowledged;
                }
            } catch (IOException | JacksonException | IllegalArgumentException e) {
                log.warn("Pushing the clock at {} to {} failed ({}); retrying", to, psp, e.toString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
            try {
                Thread.sleep(properties.clock().pushRetry());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /** One try: the acknowledgement, or empty if the simulator answered anything but 200. */
    private Optional<Acknowledged> pushOnce(String psp, Instant to) throws IOException, InterruptedException {
        HttpRequest request =
                HttpRequest.newBuilder(properties.psp(psp).url().resolve("/admin/clock/push"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("to", to.toString()))))
                        .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            log.warn("{} answered the clock push at {} with {} {}; retrying", psp, to, response.statusCode(), response.body());
            return Optional.empty();
        }
        List<String> emitted = new ArrayList<>();
        for (JsonNode eventId : json.readTree(response.body()).path("emittedEventIds")) {
            emitted.add(eventId.asString());
        }
        return Optional.of(new Acknowledged(psp, List.copyOf(emitted)));
    }

    @Override
    public void close() {
        closed = true;
        threads.shutdownNow();
    }
}
