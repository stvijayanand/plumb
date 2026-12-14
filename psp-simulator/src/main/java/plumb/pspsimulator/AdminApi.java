package plumb.pspsimulator;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The admin API, for tests, demos and drills: the simulated clock, payer step-up outcomes, the
 * chaos profile, reset, and recorded facts.
 */
@RestController
@RequestMapping("/admin")
final class AdminApi {

    record Advance(Duration by) {}

    record SetClock(Instant to) {}

    /** {@code outcome}: passed or failed. */
    record StepUpOutcome(String outcome) {}

    record RecordedFact(Fact fact, String delivery) {}

    record RecordedFacts(String psp, List<RecordedFact> facts) {}

    private final Psp psp;
    private final Webhooks webhooks;
    private final ClockOwner clockOwner;
    private final SimulatorProperties properties;

    AdminApi(Psp psp, Webhooks webhooks, ClockOwner clockOwner, SimulatorProperties properties) {
        this.psp = psp;
        this.webhooks = webhooks;
        this.clockOwner = clockOwner;
        this.properties = properties;
    }

    @GetMapping("/clock")
    ResponseEntity<Object> clock() {
        return psp.clockNow().toResponse();
    }

    /** Moves the clock forward by a duration ({@code {"by": "P3D"}}), unless an owner has it. */
    @PostMapping("/clock/advance")
    ResponseEntity<Object> advance(@RequestBody Advance request) {
        if (properties.clockOwned()) {
            return Reply.rejected(properties.name(), "clock_owned").toResponse();
        }
        if (request.by() == null || request.by().isNegative()) {
            return Reply.invalid(properties.name(), "by_must_be_a_non_negative_duration").toResponse();
        }
        return psp.advanceBy(request.by()).toResponse();
    }

    /** Sets the clock to a later instant ({@code {"to": "2027-01-11T00:00:00Z"}}), unless an owner has it. */
    @PostMapping("/clock/set")
    ResponseEntity<Object> set(@RequestBody SetClock request) {
        if (properties.clockOwned()) {
            return Reply.rejected(properties.name(), "clock_owned").toResponse();
        }
        if (request.to() == null) {
            return Reply.invalid(properties.name(), "missing_to").toResponse();
        }
        return psp.advanceTo(request.to()).toResponse();
    }

    /**
     * The owner's push (ADR 0015, {@code {"to": "..."}}): moves the clock forward, or acknowledges
     * a time it has already passed. The answer lists the facts the move emitted.
     */
    @PostMapping("/clock/push")
    ResponseEntity<Object> push(@RequestBody SetClock request) {
        if (request.to() == null) {
            return Reply.invalid(properties.name(), "missing_to").toResponse();
        }
        return psp.push(request.to()).toResponse();
    }

    /** Completes a payer's step-up as the payer's bank would ({@code {"outcome": "passed"}}). */
    @PostMapping("/payments/{attemptId}/step-up")
    ResponseEntity<Object> stepUp(@PathVariable String attemptId, @RequestBody StepUpOutcome request) {
        if (!"passed".equals(request.outcome()) && !"failed".equals(request.outcome())) {
            return Reply.invalid(properties.name(), "outcome_must_be_passed_or_failed").toResponse();
        }
        return psp.completeStepUp(attemptId, "passed".equals(request.outcome())).toResponse();
    }

    @GetMapping("/chaos")
    ResponseEntity<Object> chaos() {
        return psp.chaosNow().toResponse();
    }

    /** Sets the chaos profile; {@code {"allTimeouts": true}} alone takes the PSP down. */
    @PutMapping("/chaos")
    ResponseEntity<Object> setChaos(@RequestBody Chaos.Profile profile) {
        return psp.setChaos(profile).toResponse();
    }

    @DeleteMapping("/chaos")
    ResponseEntity<Object> clearChaos() {
        return psp.clearChaos().toResponse();
    }

    /** Clears everything; with an owner, the instance then takes the owner's time again. */
    @PostMapping("/reset")
    ResponseEntity<Object> reset() {
        psp.reset();
        clockOwner.pullInBackground();
        return psp.clockNow().toResponse();
    }

    /** Every PSP fact recorded since the last reset, in fact order, with its delivery status. */
    @GetMapping("/facts")
    RecordedFacts facts() {
        return recorded(null);
    }

    /** The facts whose webhook was never acknowledged within {@code max-deliveries}. */
    @GetMapping("/facts/undelivered")
    RecordedFacts undelivered() {
        return recorded(Webhooks.Delivery.UNDELIVERED);
    }

    private RecordedFacts recorded(Webhooks.Delivery only) {
        List<RecordedFact> facts =
                webhooks.entries().stream()
                        .filter(e -> only == null || e.delivery() == only)
                        .map(e -> new RecordedFact(e.fact, e.delivery().wireName()))
                        .toList();
        return new RecordedFacts(properties.name(), facts);
    }
}
