package plumb.orchestrator;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** A PSP simulator's admin API, as tests use it: the facts it recorded. */
final class SimulatorAdmin {

    private final Http http;

    SimulatorAdmin(URI url) {
        this.http = new Http(url);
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

    /** The types of the attempt's facts, in fact order. */
    List<String> factTypes(String attemptId) {
        return facts(attemptId).stream().map(f -> f.path("type").asString()).toList();
    }
}
