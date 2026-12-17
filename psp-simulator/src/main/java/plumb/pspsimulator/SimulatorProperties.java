package plumb.pspsimulator;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * One instance's configuration, under {@code simulator.*}. Defaults are in psp-simulator.yml;
 * Docker Compose sets the name, port, webhook URL and secret of PSP A and PSP B by environment.
 *
 * @param name the PSP's name, carried in every answer and every PSP fact
 * @param clockStart where the simulated clock starts, and where a reset puts it back
 * @param achProcessingDays business days from an ACH submit or ACH refund to its success
 * @param achFailureDays business days from an ACH submit to its failure, for a failing debit
 * @param achReturnDays business days from an ACH success (debit or refund) to its return or failure
 * @param authorizationExpiry how long a card authorization lasts if not captured or voided
 * @param stepUpTimeout how long the PSP waits for a payer to complete step-up before giving up
 * @param clockOwnerUrl the owner's clock URL (ADR 0015), answering {@code {"now": ...}}; blank
 *     means this instance keeps its own clock
 * @param clockOwnerRetry how long to wait between tries to reach the clock owner
 * @param hang how long a timeout scenario holds its answer; longer than any client timeout
 * @param retryAfter the {@code Retry-After} of a rate-limited or in-flight answer
 */
@ConfigurationProperties("simulator")
public record SimulatorProperties(
        String name,
        Instant clockStart,
        int achProcessingDays,
        int achFailureDays,
        int achReturnDays,
        Duration authorizationExpiry,
        Duration stepUpTimeout,
        String clockOwnerUrl,
        Duration clockOwnerRetry,
        Duration hang,
        Duration retryAfter,
        Webhook webhook) {

    public SimulatorProperties {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("simulator.name is required");
        }
        Objects.requireNonNull(clockStart, "simulator.clock-start");
        if (achProcessingDays < 1) {
            throw new IllegalArgumentException("simulator.ach-processing-days must be at least 1");
        }
        if (achFailureDays < 1 || achReturnDays < 1) {
            throw new IllegalArgumentException(
                    "simulator.ach-failure-days and simulator.ach-return-days must be at least 1");
        }
        Objects.requireNonNull(authorizationExpiry, "simulator.authorization-expiry");
        Objects.requireNonNull(stepUpTimeout, "simulator.step-up-timeout");
        Objects.requireNonNull(clockOwnerRetry, "simulator.clock-owner-retry");
        Objects.requireNonNull(hang, "simulator.hang");
        Objects.requireNonNull(retryAfter, "simulator.retry-after");
        Objects.requireNonNull(webhook, "simulator.webhook");
    }

    /** Whether another process owns simulated time (ADR 0015). */
    boolean clockOwned() {
        return clockOwnerUrl != null && !clockOwnerUrl.isBlank();
    }

    /**
     * Webhook delivery.
     *
     * @param url where PSP facts are POSTed; blank means record them and deliver nothing
     * @param secret the HMAC-SHA256 signing secret (a dev-only value)
     * @param maxDeliveries deliveries tried before a fact is marked undelivered
     * @param initialBackoff the wait after the first failed delivery; doubled after each failure
     * @param maxBackoff the longest wait between two deliveries of a fact
     * @param timeout how long one delivery waits for the receiver's answer
     */
    public record Webhook(
            String url,
            String secret,
            int maxDeliveries,
            Duration initialBackoff,
            Duration maxBackoff,
            Duration timeout) {

        public Webhook {
            if (secret == null || secret.isBlank()) {
                throw new IllegalArgumentException("simulator.webhook.secret is required");
            }
            if (maxDeliveries < 1) {
                throw new IllegalArgumentException("simulator.webhook.max-deliveries must be at least 1");
            }
            Objects.requireNonNull(initialBackoff, "simulator.webhook.initial-backoff");
            Objects.requireNonNull(maxBackoff, "simulator.webhook.max-backoff");
            Objects.requireNonNull(timeout, "simulator.webhook.timeout");
        }

        boolean configured() {
            return url != null && !url.isBlank();
        }
    }
}
