package plumb.pspsimulator;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The admin API, for tests, demos and drills: the simulated clock, reset, and recorded facts. */
@RestController
@RequestMapping("/admin")
final class AdminApi {

    record Advance(Duration by) {}

    record SetClock(Instant to) {}

    record RecordedFact(Fact fact, String delivery) {}

    record RecordedFacts(String psp, List<RecordedFact> facts) {}

    private final Psp psp;
    private final Webhooks webhooks;
    private final String name;

    AdminApi(Psp psp, Webhooks webhooks, SimulatorProperties properties) {
        this.psp = psp;
        this.webhooks = webhooks;
        this.name = properties.name();
    }

    @GetMapping("/clock")
    ResponseEntity<Object> clock() {
        return psp.clockNow().toResponse();
    }

    /** Moves the clock forward by a duration ({@code {"by": "P3D"}}). */
    @PostMapping("/clock/advance")
    ResponseEntity<Object> advance(@RequestBody Advance request) {
        if (request.by() == null || request.by().isNegative()) {
            return Reply.invalid(name, "by_must_be_a_non_negative_duration").toResponse();
        }
        return psp.advanceBy(request.by()).toResponse();
    }

    /** Sets the clock to a later instant ({@code {"to": "2027-01-11T00:00:00Z"}}). */
    @PostMapping("/clock/set")
    ResponseEntity<Object> set(@RequestBody SetClock request) {
        if (request.to() == null) {
            return Reply.invalid(name, "missing_to").toResponse();
        }
        return psp.advanceTo(request.to()).toResponse();
    }

    @PostMapping("/reset")
    ResponseEntity<Object> reset() {
        psp.reset();
        return psp.clockNow().toResponse();
    }

    /** Every PSP fact recorded since the last reset, in fact order, with its delivery status. */
    @GetMapping("/facts")
    RecordedFacts facts() {
        return recorded(null);
    }

    /** The facts whose webhook was never acknowledged within the attempt limit. */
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
        return new RecordedFacts(name, facts);
    }

}
