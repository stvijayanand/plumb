package plumb.orchestrator;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * When a payment or refund waiting on a webhook-only PSP fact is to be queried at the PSP (#119,
 * design doc section 11, rows 30 and 32), on the simulated clock. A PSP reports some facts only by
 * webhook, never in a call's answer; if that webhook is lost, nothing else would ever move the
 * payment on. The waits ({@code plumb.orchestrator.sweeper.webhook-waits}):
 *
 * <ul>
 *   <li>a card <i>awaiting step up</i>: <i>authorized</i> once the payer passes, <i>authentication
 *       failed</i> once they fail or the PSP gives up after 15 minutes;
 *   <li>a card <i>authorized</i> or <i>in review</i>: <i>expired</i>, past its PSP's authorization
 *       expiry plus a grace, counted from the PSP's authorization, however often the payment
 *       entered the state since (approved out of review, say);
 *   <li>an ACH debit <i>processing</i>: its success or failure, counted from the PSP's acceptance,
 *       so a cancel that came too late doesn't restart it; and <i>succeeded</i>: a return, counted
 *       from the PSP's success, so a success learned of late doesn't push it back;
 *   <li>an ACH refund <i>requested</i>, the PSP having accepted it: its success; and
 *       <i>succeeded</i>: a later failure, counted from the PSP's success.
 * </ul>
 *
 * <p>One still waiting after the query, the PSP not yet done, is queried again each recheck, at
 * the day boundary, where a clock advance stops anyway. One <i>succeeded</i> is rechecked only
 * until the return window closes: a return or a refund's failure after that relies on its webhook.
 * A success learned of late may enter <i>succeeded</i> with its first query already due, queried at
 * the next sweep or clock step, or with the return window already closed, never queried.
 */
@Component
class WebhookWaits {

    /** The payment states that wait on a webhook-only fact, for the method that has them. */
    static final Set<State> WAITING = EnumSet.of(
            State.AWAITING_STEP_UP, State.AUTHORIZED, State.IN_REVIEW, State.PROCESSING, State.SUCCEEDED);

    /**
     * A wait: the first query at {@code dueAt}, and rechecks until {@code until}, or for as long as
     * it waits if empty.
     */
    record Wait(Instant dueAt, Optional<Instant> until) {}

    /**
     * The PSP's times for an attempt, on the simulated clock, that its waits count from.
     *
     * @param authorizedAt when the PSP authorized the card
     * @param submittedAt when the PSP accepted the ACH debit
     * @param succeededAt when the PSP reported the ACH debit succeeded
     */
    record PspTimes(
            Optional<Instant> authorizedAt, Optional<Instant> submittedAt, Optional<Instant> succeededAt) {}

    private final SimulatedClock clock;
    private final OrchestratorProperties properties;

    WebhookWaits(SimulatedClock clock, OrchestratorProperties properties) {
        this.clock = clock;
        this.properties = properties;
    }

    /**
     * The wait of a payment of {@code method}, pinned to {@code psp}, that enters {@code state}
     * now, if that state waits on a webhook-only fact. A PSP time not recorded counts as now.
     */
    Optional<Wait> paymentEntering(State state, Method method, String psp, PspTimes times) {
        OrchestratorProperties.WebhookWaits waits = waits();
        Instant now = now();
        return switch (method) {
            case CARD -> switch (state) {
                case AWAITING_STEP_UP -> Optional.of(new Wait(now.plus(waits.stepUp()), Optional.empty()));
                case AUTHORIZED, IN_REVIEW -> {
                    Instant authorizedAt = times.authorizedAt().orElse(now);
                    Instant dueAt = authorizedAt.plus(properties.psp(psp).authorizationExpiry()).plus(waits.authorizationGrace());
                    yield Optional.of(new Wait(dueAt, Optional.empty()));
                }
                default -> Optional.empty();
            };
            case ACH -> switch (state) {
                case PROCESSING -> Optional.of(new Wait(achWaitFrom(times.submittedAt().orElse(now)), Optional.empty()));
                case SUCCEEDED -> succeeded(times.succeededAt().orElse(now), now);
                default -> Optional.empty();
            };
        };
    }

    /**
     * The wait of a refund of a {@code method} payment that now waits in {@code state}, the PSP
     * having accepted it: only an ACH refund waits on a webhook-only fact. {@code succeededAt} is
     * when the PSP reported its success; not recorded, it counts as now.
     */
    Optional<Wait> refundWaiting(RefundState state, Method method, Optional<Instant> succeededAt) {
        if (method != Method.ACH) {
            return Optional.empty();
        }
        return switch (state) {
            case REQUESTED -> Optional.of(new Wait(achWaitFrom(now()), Optional.empty()));
            case SUCCEEDED -> succeeded(succeededAt.orElse(now()), now());
            default -> Optional.empty();
        };
    }

    /**
     * When a payment or refund the query found still waiting is asked again: the day boundary a
     * recheck from now falls on, or the next one if that is no later than now.
     */
    Instant recheckAt() {
        Instant now = now();
        Instant at = now.plus(waits().recheck()).truncatedTo(ChronoUnit.DAYS);
        return at.isAfter(now) ? at : at.plus(1, ChronoUnit.DAYS);
    }

    /**
     * Succeeded at the PSP at {@code succeededAt}: first queried after the ACH wait, then rechecked
     * until the return window closes, both counted from then. None if the window has closed by
     * {@code now}.
     */
    private Optional<Wait> succeeded(Instant succeededAt, Instant now) {
        Instant until = succeededAt.plus(waits().achReturnWindow());
        if (until.isBefore(now)) {
            return Optional.empty();
        }
        return Optional.of(new Wait(achWaitFrom(succeededAt), Optional.of(until)));
    }

    private Instant achWaitFrom(Instant from) {
        return BusinessDays.plus(from, waits().achBusinessDays());
    }

    private Instant now() {
        return clock.instant();
    }

    private OrchestratorProperties.WebhookWaits waits() {
        return properties.sweeper().webhookWaits();
    }
}
