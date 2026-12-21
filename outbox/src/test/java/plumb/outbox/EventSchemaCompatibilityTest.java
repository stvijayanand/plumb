package plumb.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Every event schema in {@code schemas/events} only grows within its major version (ADR 0009,
 * #126). Each is compared with its baseline in {@code event-schema-baselines}, a copy of the
 * schema as its major version was first published: a field dropped, retyped or made optional fails
 * here. Adding a field means adding it to the baseline too, so it is protected from then on: a
 * baseline only ever grows, and a diff that takes anything out of one is a breaking change. A
 * change that is not additive needs a new major version: a new schema file, with a baseline of its
 * own.
 */
class EventSchemaCompatibilityTest {

    static final Path SCHEMAS = Path.of(System.getProperty("plumb.event-schemas"));
    static final Path BASELINES = Path.of(System.getProperty("plumb.event-schema-baselines"));

    static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void everySchemaKeepsWhatItsBaselinePromised() throws IOException {
        Map<String, JsonNode> schemas = read(SCHEMAS);
        Map<String, JsonNode> baselines = read(BASELINES);

        assertThat(schemas).as("schemas in " + SCHEMAS).isNotEmpty();
        assertThat(schemas.keySet())
                .as("every schema has a baseline, and no major version's schema was removed")
                .isEqualTo(baselines.keySet());
        baselines.forEach(
                (name, baseline) ->
                        assertThat(SchemaCompatibility.breakingChanges(baseline, schemas.get(name)))
                                .as("breaking changes to " + name + " within its major version")
                                .isEmpty());
    }

    private static Map<String, JsonNode> read(Path folder) throws IOException {
        Map<String, JsonNode> files = new TreeMap<>();
        try (Stream<Path> paths = Files.list(folder)) {
            for (Path path : paths.filter(p -> p.toString().endsWith(".schema.json")).toList()) {
                files.put(path.getFileName().toString(), JSON.readTree(Files.readString(path)));
            }
        }
        return files;
    }
}
