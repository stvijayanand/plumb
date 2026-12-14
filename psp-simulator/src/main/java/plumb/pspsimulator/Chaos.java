package plumb.pspsimulator;

import java.time.Duration;
import java.util.SplittableRandom;
import plumb.pspsimulator.Scenario.Behaviour;

/**
 * An instance's chaos profile (ADR 0008): faults injected at random, from a seed, so a drill
 * replays exactly. Off unless set through the admin API.
 *
 * <p>Every first call for a PSP idempotency key makes exactly two draws (latency, then fault), and
 * every PSP fact one draw, whatever they decide. So the same seed and the same order of calls give
 * the same faults. Callers hold {@link Psp}'s lock.
 */
final class Chaos {

    /**
     * The profile as set through the admin API. Absent rates are 0.
     *
     * @param seed the generator's seed; 0 if absent
     * @param latencyRate how often a call is slowed by {@code latency}
     * @param timeoutAfterSuccessRate how often a call is applied, then answered past the client timeout
     * @param errorWithEffectRate how often a call is applied, then answers 500
     * @param errorWithoutEffectRate how often a call answers 500 having done nothing
     * @param dropWebhookRate how often a fact's webhook is never sent
     * @param duplicateWebhookRate how often a fact's webhook is sent twice
     * @param outOfOrderWebhookRate how often a fact is held until the payment's next fact
     * @param allTimeouts every PSP API call hangs past the client timeout and does nothing
     */
    record Profile(
            Long seed,
            Double latencyRate,
            Duration latency,
            Double timeoutAfterSuccessRate,
            Double errorWithEffectRate,
            Double errorWithoutEffectRate,
            Double dropWebhookRate,
            Double duplicateWebhookRate,
            Double outOfOrderWebhookRate,
            Boolean allTimeouts) {

        static final Profile OFF = new Profile(0L, 0.0, Duration.ZERO, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, false);

        /** Fills absent values in. */
        Profile {
            seed = seed == null ? 0L : seed;
            latencyRate = orZero(latencyRate);
            latency = latency == null ? Duration.ZERO : latency;
            timeoutAfterSuccessRate = orZero(timeoutAfterSuccessRate);
            errorWithEffectRate = orZero(errorWithEffectRate);
            errorWithoutEffectRate = orZero(errorWithoutEffectRate);
            dropWebhookRate = orZero(dropWebhookRate);
            duplicateWebhookRate = orZero(duplicateWebhookRate);
            outOfOrderWebhookRate = orZero(outOfOrderWebhookRate);
            allTimeouts = Boolean.TRUE.equals(allTimeouts);
        }

        /** Why the profile can't be used, or null. */
        String problem() {
            for (double rate :
                    new double[] {
                        latencyRate, timeoutAfterSuccessRate, errorWithEffectRate, errorWithoutEffectRate,
                        dropWebhookRate, duplicateWebhookRate, outOfOrderWebhookRate
                    }) {
                if (rate < 0 || rate > 1) {
                    return "rate_out_of_range";
                }
            }
            if (timeoutAfterSuccessRate + errorWithEffectRate + errorWithoutEffectRate > 1) {
                return "call_fault_rates_exceed_1";
            }
            if (dropWebhookRate + duplicateWebhookRate + outOfOrderWebhookRate > 1) {
                return "webhook_fault_rates_exceed_1";
            }
            if (latency.isNegative()) {
                return "latency_negative";
            }
            return null;
        }

        private static Double orZero(Double rate) {
            return rate == null ? 0.0 : rate;
        }
    }

    /** What chaos does to one call: a delay, and a failure scenario behaviour or null. */
    record CallFault(Duration latency, Behaviour failure) {
        static final CallFault NONE = new CallFault(Duration.ZERO, null);
    }

    enum WebhookFault {
        NONE,
        DROP,
        DUPLICATE,
        HOLD
    }

    static final Chaos OFF = new Chaos(Profile.OFF);

    final Profile profile;
    private final SplittableRandom random;

    Chaos(Profile profile) {
        this.profile = profile;
        this.random = new SplittableRandom(profile.seed());
    }

    boolean on() {
        return this != OFF;
    }

    CallFault nextCall() {
        if (!on()) {
            return CallFault.NONE;
        }
        double latencyDraw = random.nextDouble();
        double faultDraw = random.nextDouble();
        Duration latency = latencyDraw < profile.latencyRate() ? profile.latency() : Duration.ZERO;
        Behaviour failure = null;
        double edge = profile.timeoutAfterSuccessRate();
        if (faultDraw < edge) {
            failure = Behaviour.TIMEOUT_AFTER;
        } else if (faultDraw < (edge += profile.errorWithEffectRate())) {
            failure = Behaviour.ERROR_WITH_EFFECT;
        } else if (faultDraw < edge + profile.errorWithoutEffectRate()) {
            failure = Behaviour.ERROR_WITHOUT_EFFECT;
        }
        return new CallFault(latency, failure);
    }

    WebhookFault nextFact() {
        if (!on()) {
            return WebhookFault.NONE;
        }
        double draw = random.nextDouble();
        double edge = profile.dropWebhookRate();
        if (draw < edge) {
            return WebhookFault.DROP;
        }
        if (draw < (edge += profile.duplicateWebhookRate())) {
            return WebhookFault.DUPLICATE;
        }
        if (draw < edge + profile.outOfOrderWebhookRate()) {
            return WebhookFault.HOLD;
        }
        return WebhookFault.NONE;
    }
}
