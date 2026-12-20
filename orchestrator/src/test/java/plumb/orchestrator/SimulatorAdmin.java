package plumb.orchestrator;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * A PSP simulator's admin API, as tests use it: its clock, the facts it recorded and their
 * delivery, and payers' step-up outcomes.
 */
final class SimulatorAdmin {

    private final Http http;

    SimulatorAdmin(URI url) {
        this.http = new Http(url);
    }

    /** Where the simulator's clock stands. */
    Instant clock() {
        return Instant.parse(http.get("/admin/clock").string("now"));
    }

    /** The facts the simulator recorded for an attempt, in fact order. */
    List<JsonNode> facts(String attemptId) {
        List<JsonNode> facts = new ArrayList<>();
        for (JsonNode recorded : http.get("/admin/facts").body().path("facts")) {
            JsonNode fact = recorded.path("fact");
            if (attemptId.equals(fact.path("attemptId").asString())) {
                facts.add(fact);
            }
        }
        return facts;
    }

    /** How each of the attempt's facts' webhook delivery stands, by event id, in fact order. */
    Map<String, String> deliveries(String attemptId) {
        Map<String, String> deliveries = new LinkedHashMap<>();
        for (JsonNode recorded : http.get("/admin/facts").body().path("facts")) {
            JsonNode fact = recorded.path("fact");
            if (attemptId.equals(fact.path("attemptId").asString())) {
                deliveries.put(fact.path("eventId").asString(), recorded.path("delivery").asString());
            }
        }
        return deliveries;
    }

    /** How the delivery of each fact of any of the attempts stands now, in fact order: one read for all. */
    List<String> deliveryStates(Collection<String> attemptIds) {
        List<String> states = new ArrayList<>();
        for (JsonNode recorded : http.get("/admin/facts").body().path("facts")) {
            if (attemptIds.contains(recorded.path("fact").path("attemptId").asString())) {
                states.add(recorded.path("delivery").asString());
            }
        }
        return states;
    }

    /** Sets the simulator's chaos profile (psp-simulator/README.md, Chaos). */
    void chaos(String profile) {
        expectOk(http.put("/admin/chaos", profile), "chaos profile");
    }

    /**
     * Moves the simulator's clock forward by an ISO-8601 duration. Only for an instance that keeps
     * its own clock: one with a clock owner refuses it.
     */
    void advance(String by) {
        expectOk(http.post("/admin/clock/advance", Map.of(), "{\"by\":\"%s\"}".formatted(by)), "clock advance");
    }

    /** Clears the simulator's payments, refunds, idempotency records, facts and chaos, and resets its clock. */
    void reset() {
        expectOk(http.post("/admin/reset", Map.of(), "{}"), "reset");
    }

    private static void expectOk(Http.Response response, String call) {
        if (response.status() != 200) {
            throw new IllegalStateException(call + " refused: " + response.status() + " " + response.text());
        }
    }

    /** Turns chaos off. */
    void clearChaos() {
        http.delete("/admin/chaos");
    }

    /**
     * Reports the payer's step-up outcome for an attempt, {@code passed} or {@code failed}, as the
     * payer's bank would: the PSP's answer.
     */
    Http.Response stepUp(String attemptId, String outcome) {
        return http.post(
                "/admin/payments/" + attemptId + "/step-up",
                Map.of(),
                "{\"outcome\":\"%s\"}".formatted(outcome));
    }

    /** The types of the attempt's facts, in fact order. */
    List<String> factTypes(String attemptId) {
        return facts(attemptId).stream().map(f -> f.path("type").asString()).toList();
    }
}
