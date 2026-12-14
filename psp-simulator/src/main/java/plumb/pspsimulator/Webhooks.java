package plumb.pspsimulator;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Records every PSP fact and delivers it by webhook, at least once: POSTed to the configured URL,
 * signed, and retried with exponential backoff on wall-clock time until the receiver answers 2xx
 * or {@code max-deliveries} run out, when the fact is marked undelivered.
 *
 * <p>Deliveries run one at a time, in the order they were sent, so facts arrive in fact order
 * unless a scenario holds one back or a failed delivery is retried later.
 */
@Component
final class Webhooks implements AutoCloseable {

    /** Carries {@code t=<unix seconds>,v1=<hex HMAC-SHA256 of "<t>.<body>">}. */
    static final String SIGNATURE_HEADER = "Psp-Signature";

    enum Delivery implements WireName {
        /** Held back by the out-of-order scenario until the payment's next fact. */
        HELD,
        /** Being delivered, or waiting to retry. */
        SENDING,
        DELIVERED,
        /** The receiver never acknowledged it within {@code max-deliveries}. */
        UNDELIVERED,
        /** No webhook URL is configured: recorded, never sent. */
        NOT_SENT,
        /** Dropped by the chaos profile: recorded, never sent. */
        DROPPED
    }

    /** A recorded fact and how its delivery stands. */
    final class Entry {
        final Fact fact;
        final byte[] body;
        private final long generation;
        private Delivery delivery;

        private Entry(Fact fact, byte[] body, long generation) {
            this.fact = fact;
            this.body = body;
            this.generation = generation;
        }

        Delivery delivery() {
            synchronized (Webhooks.this) {
                return delivery;
            }
        }
    }

    private final SimulatorProperties.Webhook config;
    private final JsonMapper json;
    private final HttpClient http;
    private final ScheduledExecutorService deliveries;
    /**
     * Held while one delivery checks it still belongs to the current generation and POSTs, so a
     * reset waits for a delivery in progress and nothing from before a reset arrives after it.
     */
    private final ReentrantLock posting = new ReentrantLock();

    // Guarded by this.
    private final List<Entry> entries = new ArrayList<>();
    private long generation;

    Webhooks(SimulatorProperties properties, JsonMapper json) {
        this.config = properties.webhook();
        this.json = json;
        this.http =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(config.timeout())
                        .build();
        this.deliveries =
                Executors.newSingleThreadScheduledExecutor(
                        r -> {
                            Thread t = new Thread(r, "webhook-delivery");
                            t.setDaemon(true);
                            return t;
                        });
    }

    /** Records {@code fact} and delivers it {@code copies} times, each with the same event id. */
    synchronized Entry send(Fact fact, int copies) {
        Entry entry = record(fact);
        start(entry, copies);
        return entry;
    }

    /** Records {@code fact} without delivering it until {@link #release}. */
    synchronized Entry hold(Fact fact) {
        Entry entry = record(fact);
        entry.delivery = Delivery.HELD;
        return entry;
    }

    /** Records {@code fact} and never delivers it, as a lost webhook. */
    synchronized void drop(Fact fact) {
        record(fact).delivery = Delivery.DROPPED;
    }

    synchronized void release(Entry entry) {
        if (entry.generation == generation && entry.delivery == Delivery.HELD) {
            start(entry, 1);
        }
    }

    synchronized List<Entry> entries() {
        return List.copyOf(entries);
    }

    /** Forgets every fact; deliveries already scheduled are dropped, one in progress finishes first. */
    void reset() {
        posting.lock();
        try {
            synchronized (this) {
                entries.clear();
                generation++;
            }
        } finally {
            posting.unlock();
        }
    }

    @Override
    public void close() {
        deliveries.shutdownNow();
    }

    private Entry record(Fact fact) {
        Entry entry = new Entry(fact, json.writeValueAsBytes(fact), generation);
        entries.add(entry);
        return entry;
    }

    private void start(Entry entry, int copies) {
        if (!config.configured()) {
            entry.delivery = Delivery.NOT_SENT;
            return;
        }
        entry.delivery = Delivery.SENDING;
        for (int i = 0; i < copies; i++) {
            deliveries.execute(() -> deliver(entry, 1));
        }
    }

    /** Delivers {@code entry} for the {@code delivery}th time. */
    private void deliver(Entry entry, int delivery) {
        boolean acknowledged;
        posting.lock();
        try {
            synchronized (this) {
                if (entry.generation != generation) {
                    return;
                }
            }
            acknowledged = post(entry.body);
        } finally {
            posting.unlock();
        }
        synchronized (this) {
            if (entry.generation != generation) {
                return;
            }
            if (acknowledged) {
                entry.delivery = Delivery.DELIVERED;
            } else if (delivery >= config.maxDeliveries()) {
                if (entry.delivery != Delivery.DELIVERED) {
                    entry.delivery = Delivery.UNDELIVERED;
                }
            } else {
                deliveries.schedule(
                        () -> deliver(entry, delivery + 1),
                        backoff(delivery).toMillis(),
                        TimeUnit.MILLISECONDS);
            }
        }
    }

    /** The wait after {@code failed} failed deliveries: the initial backoff, doubled each time. */
    private Duration backoff(int failed) {
        Duration wait = config.initialBackoff();
        for (int i = 1; i < failed && wait.compareTo(config.maxBackoff()) < 0; i++) {
            wait = wait.multipliedBy(2);
        }
        return wait.compareTo(config.maxBackoff()) > 0 ? config.maxBackoff() : wait;
    }

    private boolean post(byte[] body) {
        HttpRequest request =
                HttpRequest.newBuilder(URI.create(config.url()))
                        .timeout(config.timeout())
                        .header("Content-Type", "application/json")
                        .header(SIGNATURE_HEADER, signature(body))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build();
        try {
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            return status >= 200 && status < 300;
        } catch (java.io.IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Signs with the wall-clock time of the delivery, which is what a receiver checks a
     * signature's age against; the fact itself carries simulated time.
     */
    private String signature(byte[] body) {
        long timestamp = Instant.now().getEpochSecond();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(config.secret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(body);
            return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal());
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }
}
