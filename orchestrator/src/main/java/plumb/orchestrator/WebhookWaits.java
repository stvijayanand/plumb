package plumb.orchestrator;

import java.time.Instant;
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
 *       expiry plus a grace;
 *   <li>an ACH debit <i>processing</i>: its success or failure; and <i>succeeded</i>: a return;
 *   <li>an ACH refund <i>requested</i>, the PSP having accepted it: its success; and
 *       <i>succeeded</i>: a later failure.
 * </ul>
 *
 * <p>Each counts from when the payment or refund entered the state. One still waiting after the
 * query, the PSP not yet done, is queried again a recheck later, except in <i>succeeded</i>, which
 * is queried once: a return or a refund's failure that comes later still comes by webhook.
 */
@Component
class WebhookWaits {

    /** The payment states that wait on a webhook-only fact, for the method that has them. */
    static final Set<State> WAITING = EnumSet.of(
            State.AWAITING_STEP_UP, State.AUTHORIZED, State.IN_REVIEW, State.PROCESSING, State.SUCCEEDED);

    private final SimulatedClock clock;
    private final OrchestratorProperties properties;

    WebhookWaits(SimulatedClock clock, OrchestratorProperties properties) {
        this.clock = clock;
        this.properties = properties;
    }

    /**
     * When a payment of {@code method}, pinned to {@code psp}, that enters {@code state} now is to
     * be queried, if that state waits on a webhook-only fact.
     */
    Optional<Instant> queryDueOnEntering(State state, Method method, String psp) {
        OrchestratorProperties.WebhookWaits waits = waits();
        return switch (method) {
            case CARD -> switch (state) {
                case AWAITING_STEP_UP -> Optional.of(now().plus(waits.stepUp()));
                case AUTHORIZED, IN_REVIEW ->
                        Optional.of(now().plus(properties.psp(psp).authorizationExpiry()).plus(waits.authorizationGrace()));
                default -> Optional.empty();
            };
            case ACH -> state == State.PROCESSING || state == State.SUCCEEDED ? Optional.of(achBusinessDaysFromNow()) : Optional.empty();
        };
    }

    /**
     * When a refund of a {@code method} payment is to be queried, as it now waits in {@code
     * state}, the PSP having accepted it: only an ACH refund waits on a webhook-only fact.
     */
    Optional<Instant> refundQueryDue(RefundState state, Method method) {
        boolean waiting = state == RefundState.REQUESTED || state == RefundState.SUCCEEDED;
        return method == Method.ACH && waiting ? Optional.of(achBusinessDaysFromNow()) : Optional.empty();
    }

    /** When a payment the query found still waiting in {@code state} is queried again, if at all. */
    Optional<Instant> paymentQueryAgain(State state) {
        return state == State.SUCCEEDED ? Optional.empty() : Optional.of(now().plus(waits().recheck()));
    }

    /** When a refund the query found still waiting in {@code state} is queried again, if at all. */
    Optional<Instant> refundQueryAgain(RefundState state) {
        return state == RefundState.SUCCEEDED ? Optional.empty() : Optional.of(now().plus(waits().recheck()));
    }

    private Instant achBusinessDaysFromNow() {
        return BusinessDays.plus(now(), waits().achBusinessDays());
    }

    private Instant now() {
        return clock.instant();
    }

    private OrchestratorProperties.WebhookWaits waits() {
        return properties.sweeper().webhookWaits();
    }
}
