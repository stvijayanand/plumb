package plumb.orchestrator;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The orchestrator's settings, under {@code plumb.orchestrator}. Defaults are in application.yml.
 *
 * @param clockStart where the simulated clock starts on a fresh database (ADR 0015)
 * @param clock how an advance drives the simulators
 * @param psps each PSP by name: {@code psp-a}, {@code psp-b}
 * @param routing each method's PSPs, in the order the router tries them, primary first
 * @param pspTimeout how long a PSP call waits for its answer before its outcome is unknown
 * @param captureWorker the capture worker's polling
 * @param inboxWorker the inbox worker's polling
 * @param sweeper the sweeper's polling
 * @param t3 how a request retries T3, after its PSP call, when Postgres stalls
 * @param webhookTolerance how far a webhook signature's timestamp may be from now, either way, on
 *     the wall clock: an older signature is a replay and is rejected
 * @param idempotency the API idempotency records' upkeep
 * @param risk the risk call's deadline and circuit breaker, and the fallback policy
 * @param fees the platform and PSP fee schedules
 * @param retries automatic retries' delays, on the simulated clock
 */
@ConfigurationProperties("plumb.orchestrator")
record OrchestratorProperties(
        Instant clockStart,
        @DefaultValue ClockSteps clock,
        Map<String, Psp> psps,
        Map<Method, List<String>> routing,
        @DefaultValue("10s") Duration pspTimeout,
        CaptureWorker captureWorker,
        @DefaultValue InboxWorker inboxWorker,
        @DefaultValue Sweeper sweeper,
        @DefaultValue T3 t3,
        @DefaultValue("5m") Duration webhookTolerance,
        @DefaultValue Idempotency idempotency,
        @DefaultValue Risk risk,
        Fees fees,
        @DefaultValue Retries retries) {

    OrchestratorProperties {
        Objects.requireNonNull(clockStart, "plumb.orchestrator.clock-start");
        psps = Map.copyOf(psps);
        routing = routing == null ? Map.of() : Map.copyOf(routing);
        for (Method method : Method.values()) {
            String key = "plumb.orchestrator.routing." + method.wireName();
            if (psps.values().stream().noneMatch(psp -> psp.supports(method))) {
                throw new IllegalArgumentException("No PSP in plumb.orchestrator.psps supports " + method.wireName());
            }
            List<String> names = names(routing, method);
            if (names.isEmpty()) {
                throw new IllegalArgumentException(key + " names no PSP");
            }
            for (String name : names) {
                if (!psps.containsKey(name)) {
                    throw new IllegalArgumentException(key + " names " + name + ", which is not a configured PSP");
                }
                if (!psps.get(name).supports(method)) {
                    throw new IllegalArgumentException(
                            key + " names " + name + ", which does not support " + method.wireName());
                }
            }
        }
        Objects.requireNonNull(captureWorker, "plumb.orchestrator.capture-worker");
        fees = fees == null ? new Fees(Map.of(), Map.of()) : fees;
    }

    /** The PSPs an attempt for {@code method} may be routed to, primary first. */
    List<String> routing(Method method) {
        return names(routing, method);
    }

    private static List<String> names(Map<Method, List<String>> routing, Method method) {
        List<String> names = routing.get(method);
        return names == null ? List.of() : names.stream().filter(n -> !n.isBlank()).toList();
    }

    /** Every configured PSP's name. */
    Set<String> pspNames() {
        return psps.keySet();
    }

    /** Whether a PSP of this name is configured. */
    boolean hasPsp(String name) {
        return psps.containsKey(name);
    }

    Psp psp(String name) {
        Psp psp = psps.get(name);
        if (psp == null) {
            throw new IllegalArgumentException("No PSP named " + name);
        }
        return psp;
    }

    /**
     * One PSP.
     *
     * @param url its API's base URL
     * @param authorizationExpiry how long its card authorizations last, which the pending entry's
     *     expiry is counted from
     * @param webhookSecret the secret its webhooks are signed with (HMAC-SHA256)
     * @param methods the methods it supports: only these are routed to it
     * @param circuitBreaker its circuit breaker (#137), which every call on it feeds and only the
     *     router consults; by default the risk breaker's defaults
     */
    record Psp(
            URI url,
            @DefaultValue("7d") Duration authorizationExpiry,
            String webhookSecret,
            Set<Method> methods,
            @DefaultValue CircuitBreakerSettings circuitBreaker) {

        Psp {
            Objects.requireNonNull(url, "url");
            if (webhookSecret == null || webhookSecret.isBlank()) {
                throw new IllegalArgumentException("each PSP needs a webhook-secret");
            }
            if (methods == null || methods.isEmpty()) {
                throw new IllegalArgumentException("each PSP needs the methods it supports");
            }
            methods = Set.copyOf(methods);
            circuitBreaker = circuitBreaker == null ? CircuitBreakerSettings.DEFAULTS : circuitBreaker;
        }

        boolean supports(Method method) {
            return methods.contains(method);
        }
    }

    /**
     * How an advance drives the simulators (ADR 0015).
     *
     * @param pushRetry the wait between two tries of a push a simulator didn't acknowledge
     * @param pushPatience how long a step waits for a simulator's acknowledgement before it goes on
     *     without it; the push is still retried until acknowledged, or until a later step's push
     *     carries the simulator further
     * @param factPatience how long a step waits for the facts the simulators reported emitting to
     *     reach the inbox before it goes on without them (a webhook the PSP dropped never comes)
     */
    record ClockSteps(
            @DefaultValue("1s") Duration pushRetry,
            @DefaultValue("30s") Duration pushPatience,
            @DefaultValue("5s") Duration factPatience) {}

    record CaptureWorker(@DefaultValue("1s") Duration interval) {}

    record InboxWorker(@DefaultValue("1s") Duration interval) {}

    /**
     * The sweeper. A payment is stuck once it has waited on Plumb longer than the idempotency lock,
     * {@link Idempotency#lockDuration}, so it never takes a payment over from a live request.
     *
     * @param interval how often it looks for stuck payments
     * @param webhookWaits how long a payment or refund waits on a webhook-only PSP fact before the
     *     sweeper queries the PSP for it (#119)
     */
    record Sweeper(@DefaultValue("5s") Duration interval, @DefaultValue WebhookWaits webhookWaits) {}

    /**
     * How long a payment or refund waits on a PSP fact that comes only by webhook, on the simulated
     * clock, before the sweeper queries the PSP and applies the facts it answers (#119): a lost
     * webhook would otherwise leave it waiting for good.
     *
     * @param stepUp a card <i>awaiting step up</i>: the PSP gives up after 15 minutes
     * @param authorizationGrace a card <i>authorized</i> or <i>in review</i>: past its PSP's
     *     authorization expiry by this much
     * @param achBusinessDays an ACH debit <i>processing</i> (it succeeds or fails within 2 business
     *     days) or <i>succeeded</i> (a return follows within 2), and an ACH refund <i>requested</i>
     *     once the PSP accepted it, or <i>succeeded</i> (a failure follows within 2)
     * @param recheck a payment or refund still waiting after the query, the PSP not yet done, is
     *     queried again about this much later, at a day boundary
     * @param achReturnWindow how long after it succeeded an ACH debit or refund is still rechecked,
     *     for a return or a failure whose webhook was lost: Nacha's longest return window, 60 days
     *     for an unauthorized debit
     */
    record WebhookWaits(
            @DefaultValue("30m") Duration stepUp,
            @DefaultValue("1h") Duration authorizationGrace,
            @DefaultValue("3") int achBusinessDays,
            @DefaultValue("1d") Duration recheck,
            @DefaultValue("60d") Duration achReturnWindow) {

        WebhookWaits {
            if (stepUp.isNegative() || authorizationGrace.isNegative() || achBusinessDays < 0
                    || achReturnWindow.isNegative() || !recheck.isPositive()) {
                throw new IllegalArgumentException(
                        "plumb.orchestrator.sweeper.webhook-waits must not be negative, and recheck must be positive");
            }
        }
    }

    /**
     * T3's retries (failure-mode row 22).
     *
     * @param tries how many times a request tries T3 before it answers a retryable 503 and
     *     leaves the payment for a replay or the sweeper
     * @param backoff the wait between two tries
     */
    record T3(@DefaultValue("3") int tries, @DefaultValue("200ms") Duration backoff) {

        T3 {
            if (tries < 1) {
                throw new IllegalArgumentException("plumb.orchestrator.t3.tries must be at least 1");
            }
        }
    }

    /**
     * API idempotency records (ADR 0007).
     *
     * @param lockDuration how long a claim holds its key before a replay may take it over; it must
     *     outlast the risk budget plus the PSP timeout
     * @param purgeInterval how often records past their 7 days are purged
     */
    record Idempotency(
            @DefaultValue("30s") Duration lockDuration, @DefaultValue("1h") Duration purgeInterval) {

        Idempotency {
            if (lockDuration.isNegative() || lockDuration.isZero()) {
                throw new IllegalArgumentException("plumb.orchestrator.idempotency.lock-duration must be positive");
            }
        }
    }

    /**
     * The risk call (ADRs 0010 and 0012).
     *
     * @param client {@code http}: the risk service at {@code url}; {@code stub}: the in-process
     *     stub, for tests
     * @param url where the risk service is, for the {@code http} client
     * @param deadline how long the orchestrator waits for a risk decision before the fallback
     *     applies; the call is never retried
     * @param circuitBreaker the circuit breaker around the call
     * @param fallbackPolicy the fallback policy
     */
    record Risk(
            @DefaultValue("http") String client,
            @DefaultValue("http://localhost:8090") URI url,
            @DefaultValue("100ms") Duration deadline,
            @DefaultValue CircuitBreakerSettings circuitBreaker,
            @DefaultValue FallbackPolicy fallbackPolicy) {

        Risk {
            if (deadline.isNegative() || deadline.isZero()) {
                throw new IllegalArgumentException("plumb.orchestrator.risk.deadline must be positive");
            }
        }
    }

    /**
     * A circuit breaker's settings.
     *
     * @param failureThreshold how many failed calls in a row open it
     * @param openFor how long it stays open before it lets one probe through
     */
    record CircuitBreakerSettings(
            @DefaultValue("5") int failureThreshold, @DefaultValue("10s") Duration openFor) {

        /** The defaults above, for a breaker built outside configuration binding. */
        static final CircuitBreakerSettings DEFAULTS = new CircuitBreakerSettings(5, Duration.ofSeconds(10));
    }

    /**
     * The fallback policy (ADR 0012): card falls back to step up; ACH is approved up to {@code
     * achCap} and declined above it. Changed only by pull request, with a new version, which every
     * fallback records.
     *
     * @param version the policy's version
     * @param achCap the largest ACH amount, in cents, the fallback approves
     */
    record FallbackPolicy(
            @DefaultValue("fallback-v1") String version, @DefaultValue("500000") long achCap) {

        /**
         * The fallback for an attempt the risk service gave no decision for, flagged with {@code
         * reason}: card → step up; ACH → approve up to the cap, decline above it, which ends the
         * attempt {@code RISK_UNAVAILABLE}.
         */
        Payments.RiskOutcome outcome(RiskClient.RiskRequest request, String reason) {
            RiskDecision value =
                    switch (request.method()) {
                        case CARD -> RiskDecision.STEP_UP;
                        case ACH -> request.amount() <= achCap ? RiskDecision.APPROVE : RiskDecision.DECLINE;
                    };
            return Payments.RiskOutcome.fallback(value, version, reason);
        }
    }

    /**
     * Automatic retries (design doc section 6), on the simulated clock. A payment has up to {@value
     * #MAX_COUNTED_ATTEMPTS} counted attempts.
     *
     * @param cardSoftDeclineDelay how many business days after a card soft decline the next attempt
     *     opens
     * @param achReinitiationDelay how many business days after an ACH R01 the debit is reinitiated
     * @param abandonedAfter how long a payment waits in <i>created</i> after an uncounted attempt,
     *     with no retry, before the sweeper cancels it
     */
    record Retries(
            @DefaultValue("1") int cardSoftDeclineDelay,
            @DefaultValue("2") int achReinitiationDelay,
            @DefaultValue("7d") Duration abandonedAfter) {

        /** The cap: 3 counted attempts, which for ACH R01 is the first and Nacha's two reinitiations. */
        static final int MAX_COUNTED_ATTEMPTS = 3;

        Retries {
            if (cardSoftDeclineDelay < 0 || achReinitiationDelay < 0) {
                throw new IllegalArgumentException("plumb.orchestrator.retries delays must not be negative");
            }
        }

        /** How many business days after a retryable failure of {@code method} the next attempt opens. */
        int delay(Method method) {
            return switch (method) {
                case CARD -> cardSoftDeclineDelay;
                case ACH -> achReinitiationDelay;
            };
        }
    }

    /**
     * Fee schedules, as percentages of the captured amount. A method or PSP not listed gets the
     * design doc's worked example.
     *
     * @param platform the platform's fee by method
     * @param psp each PSP's fee by method
     */
    record Fees(Map<Method, BigDecimal> platform, Map<String, Map<Method, BigDecimal>> psp) {

        static final BigDecimal DEFAULT_PLATFORM = BigDecimal.valueOf(4);
        static final BigDecimal DEFAULT_PSP = BigDecimal.valueOf(3);

        Fees {
            platform = platform == null ? Map.of() : Map.copyOf(platform);
            psp = psp == null ? Map.of() : Map.copyOf(psp);
        }

        BigDecimal platformPercentage(Method method) {
            return platform.getOrDefault(method, DEFAULT_PLATFORM);
        }

        BigDecimal pspPercentage(String pspName, Method method) {
            return psp.getOrDefault(pspName, Map.of()).getOrDefault(method, DEFAULT_PSP);
        }
    }
}
