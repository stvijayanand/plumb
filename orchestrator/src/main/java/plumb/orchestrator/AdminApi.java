package plumb.orchestrator;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The admin API, for development only and unauthenticated, like the simulator's (spec #91).
 * Merchants, what the PSP fact inbox holds, and the simulated clock; analyst decisions come
 * later.
 */
@RestController
@RequestMapping("/admin")
class AdminApi {

    record CreateMerchant(String merchantId, String tier, String apiKey) {}

    record Advance(Duration by) {}

    record SetClock(Instant to) {}

    record ClockNow(Instant now) {}

    /** A stored PSP fact as the admin API shows it, with how it was applied, if it has been. */
    record InboxFact(
            String psp,
            String eventId,
            String type,
            String attemptId,
            Instant receivedAt,
            String outcome) {}

    private final Merchants merchants;
    private final Inbox inbox;
    private final ClockAdvances clockAdvances;

    AdminApi(Merchants merchants, Inbox inbox, ClockAdvances clockAdvances) {
        this.merchants = merchants;
        this.inbox = inbox;
        this.clockAdvances = clockAdvances;
    }

    /** Where the simulated clock stands: what the simulators pull when they start (ADR 0015). */
    @GetMapping("/clock")
    ClockNow clock() {
        return new ClockNow(clockAdvances.now());
    }

    /**
     * Advances the simulated clock by a duration ({@code {"by": "P3D"}}), driving both simulators
     * with it step by step. It takes no idempotency key: a retry advances again.
     */
    @PostMapping("/clock/advance")
    ResponseEntity<Object> advance(@RequestBody Advance request) {
        if (request.by() == null || request.by().isNegative()) {
            return ApiError.invalid("by_must_be_a_non_negative_duration");
        }
        return ResponseEntity.ok(new ClockNow(clockAdvances.advance(request.by())));
    }

    /**
     * Sets the simulated clock to an instant ({@code {"to": "2027-01-11T00:00:00Z"}}), like an
     * advance to it. Safe to retry: setting the time it already stands at changes nothing. An
     * earlier instant is a 409, and changes nothing.
     */
    @PostMapping("/clock/set")
    ResponseEntity<Object> set(@RequestBody SetClock request) {
        if (request.to() == null) {
            return ApiError.invalid("to_required");
        }
        return clockAdvances.set(request.to())
                .<ResponseEntity<Object>>map(now -> ResponseEntity.ok(new ClockNow(now)))
                .orElseGet(() -> ApiError.of(HttpStatus.CONFLICT, "clock_cannot_move_backwards", null));
    }

    /**
     * The PSP facts the inbox holds for an attempt, in the order they came, each with its outcome
     * ({@code applied}, {@code ignored}, {@code break}, {@code unhandled}) or null while it waits.
     */
    @GetMapping("/inbox")
    Map<String, Object> inbox(@RequestParam String attemptId) {
        return Map.of(
                "facts",
                inbox.facts(attemptId).stream()
                        .map(
                                stored ->
                                        new InboxFact(
                                                stored.fact().psp(),
                                                stored.fact().eventId(),
                                                stored.fact().type(),
                                                stored.fact().attemptId(),
                                                stored.receivedAt(),
                                                stored.outcome()
                                                        .map(PspFacts.Outcome::wireName)
                                                        .orElse(null)))
                        .toList());
    }

    /**
     * Creates a merchant with its tier and API key and opens its ledger accounts: 201. A merchant
     * that exists already is left as it is: 200 with it.
     */
    @PostMapping("/merchants")
    ResponseEntity<Object> createMerchant(@RequestBody CreateMerchant request) {
        if (blank(request.merchantId()) || request.merchantId().length() > 255) {
            return ApiError.invalid("merchant_id_required");
        }
        if (blank(request.apiKey())) {
            return ApiError.invalid("api_key_required");
        }
        if (blank(request.tier()) || !merchants.tierExists(request.tier())) {
            return ApiError.invalid("unknown_tier");
        }
        Merchants.Created created =
                merchants.create(request.merchantId(), request.tier(), request.apiKey());
        return ResponseEntity.status(created.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(created.merchant());
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
