package plumb.outbox;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import tools.jackson.databind.JsonNode;

/**
 * The JSON Schema of every event type, one per type and major {@code schema_version} (ADR 0009,
 * #126). The files live in {@code schemas/events} at the repository root, which the build copies
 * onto the classpath under {@value #LOCATION}, each named {@code <type>.v<version>.schema.json}.
 * Formats such as {@code uuid} and {@code date-time} are asserted, not just annotations.
 */
final class EventSchemas {

    /** Where the schema files are on the classpath. */
    static final String LOCATION = "event-schemas";

    private static final Pattern FILE_NAME = Pattern.compile("(.+)\\.v([1-9][0-9]*)\\.schema\\.json");

    private final Map<Key, Schema> schemas;

    private EventSchemas(Map<Key, Schema> schemas) {
        this.schemas = Map.copyOf(schemas);
    }

    /** Every schema file on the classpath, in any jar or folder. */
    static EventSchemas load() {
        SchemaRegistry registry =
                SchemaRegistry.withDefaultDialect(
                        SpecificationVersion.DRAFT_2020_12,
                        builder ->
                                builder.schemaRegistryConfig(
                                        SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build()));
        Map<Key, Schema> schemas = new HashMap<>();
        try {
            Resource[] files =
                    new PathMatchingResourcePatternResolver()
                            .getResources("classpath*:" + LOCATION + "/*.schema.json");
            for (Resource file : files) {
                Matcher name = FILE_NAME.matcher(file.getFilename());
                if (!name.matches()) {
                    throw new IllegalStateException(
                            "An event schema must be named <type>.v<version>.schema.json: " + file);
                }
                Key key = new Key(name.group(1), Integer.parseInt(name.group(2)));
                try (InputStream in = file.getInputStream()) {
                    if (schemas.put(key, registry.getSchema(in)) != null) {
                        throw new IllegalStateException("Two schemas for " + key + ": one is " + file);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (schemas.isEmpty()) {
            // Fail at startup, not at every append.
            throw new IllegalStateException("No event schemas on the classpath under " + LOCATION);
        }
        return new EventSchemas(schemas);
    }

    /**
     * Checks the payload against its type's schema.
     *
     * @throws InvalidEventException if it breaks the schema, or there is none for its type and
     *     version
     */
    void validate(String type, int schemaVersion, JsonNode payload) {
        Key key = new Key(type, schemaVersion);
        Schema schema = schemas.get(key);
        if (schema == null) {
            throw new InvalidEventException("No schema for event type " + key);
        }
        List<Error> errors = schema.validate(payload);
        if (!errors.isEmpty()) {
            throw new InvalidEventException(
                    "Event " + key + " breaks its schema: "
                            + errors.stream().map(Error::toString).collect(Collectors.joining("; ")));
        }
    }

    private record Key(String type, int schemaVersion) {

        @Override
        public String toString() {
            return type + " v" + schemaVersion;
        }
    }
}
