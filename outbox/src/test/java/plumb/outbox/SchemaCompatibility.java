package plumb.outbox;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;

/**
 * Compares two schemas of one event type and major {@code schema_version} (ADR 0009, #126): what a
 * consumer of the older one could rely on that the newer one no longer promises. Changes within a
 * major version are additive only, so any such change is breaking: a field dropped, its type or
 * format changed (null allowed where it was not counts), or a required field made optional. New
 * fields are fine. It follows {@code properties} of objects and {@code items} of arrays; the
 * schemas use no {@code $ref}.
 */
final class SchemaCompatibility {

    private SchemaCompatibility() {}

    /** Each breaking change from {@code baseline} to {@code current}, as {@code <path>: <what>}. */
    static List<String> breakingChanges(JsonNode baseline, JsonNode current) {
        List<String> changes = new ArrayList<>();
        compare("", baseline, current, changes);
        return changes;
    }

    private static void compare(String path, JsonNode baseline, JsonNode current, List<String> changes) {
        String types = types(baseline);
        if (!types.equals(types(current))) {
            changes.add(path + ": type " + types + " became " + types(current));
            return;
        }
        String format = baseline.path("format").asString("none");
        if (!format.equals(current.path("format").asString("none"))) {
            changes.add(path + ": format " + format + " became " + current.path("format").asString("none"));
        }
        Set<String> required = names(current.path("required"));
        for (String name : names(baseline.path("required"))) {
            if (!required.contains(name)) {
                changes.add(field(path, name) + ": no longer required");
            }
        }
        for (var property : baseline.path("properties").properties()) {
            JsonNode now = current.path("properties").get(property.getKey());
            if (now == null) {
                changes.add(field(path, property.getKey()) + ": dropped");
            } else {
                compare(field(path, property.getKey()), property.getValue(), now, changes);
            }
        }
        if (baseline.has("items")) {
            compare(path + "[]", baseline.get("items"), current.path("items"), changes);
        }
    }

    private static String field(String path, String name) {
        return path.isEmpty() ? name : path + "." + name;
    }

    /** The {@code type} keyword: one type as itself, several as {@code [a, b]}, sorted. */
    private static String types(JsonNode schema) {
        JsonNode type = schema.path("type");
        if (type.isArray()) {
            return type.valueStream().map(JsonNode::asString).sorted().toList().toString();
        }
        return type.asString("none");
    }

    private static Set<String> names(JsonNode array) {
        Set<String> names = new HashSet<>();
        array.valueStream().map(JsonNode::asString).forEach(names::add);
        return new TreeSet<>(names);
    }
}
