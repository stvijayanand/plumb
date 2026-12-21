package plumb.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Within a major {@code schema_version}, a schema may only grow (ADR 0009, #126): a field a
 * consumer could read must stay, keep its type and stay required.
 */
class SchemaCompatibilityTest {

    static final String BASELINE =
            """
            {"type": "object", "required": ["id", "amount", "lines"],
             "properties": {
               "id": {"type": "string", "format": "uuid"},
               "amount": {"type": "integer"},
               "note": {"type": ["string", "null"]},
               "lines": {"type": "array", "items": {
                 "type": "object", "required": ["side"],
                 "properties": {"side": {"type": "string"}}}}}}
            """;

    @Test
    void anUnchangedSchemaIsCompatible() {
        assertThat(SchemaCompatibility.breakingChanges(json(BASELINE), json(BASELINE))).isEmpty();
    }

    @Test
    void addingAFieldIsCompatible() {
        String current = BASELINE.replace("\"amount\": {\"type\": \"integer\"},",
                "\"amount\": {\"type\": \"integer\"}, \"currency\": {\"type\": \"string\"},");

        assertThat(SchemaCompatibility.breakingChanges(json(BASELINE), json(current))).isEmpty();
    }

    @Test
    void reorderingATypeListIsCompatible() {
        String current = BASELINE.replace("\"note\": {\"type\": [\"string\", \"null\"]}", "\"note\": {\"type\": [\"null\", \"string\"]}");

        assertThat(current).isNotEqualTo(BASELINE);
        assertThat(SchemaCompatibility.breakingChanges(json(BASELINE), json(current))).isEmpty();
    }

    @Test
    void droppingAFieldIsBreaking() {
        String current = BASELINE.replace("\"amount\": {\"type\": \"integer\"},", "");

        assertThat(SchemaCompatibility.breakingChanges(json(BASELINE), json(current)))
                .containsExactly("amount: dropped");
    }

    @Test
    void retypingAFieldIsBreaking() {
        String current = BASELINE.replace("\"amount\": {\"type\": \"integer\"}", "\"amount\": {\"type\": \"string\"}");

        assertThat(SchemaCompatibility.breakingChanges(json(BASELINE), json(current)))
                .containsExactly("amount: type integer became string");
    }

    @Test
    void makingAFieldNullableOrDroppingItsFormatIsBreaking() {
        String current =
                BASELINE.replace("\"amount\": {\"type\": \"integer\"}", "\"amount\": {\"type\": [\"integer\", \"null\"]}")
                        .replace("\"id\": {\"type\": \"string\", \"format\": \"uuid\"}", "\"id\": {\"type\": \"string\"}");

        assertThat(SchemaCompatibility.breakingChanges(json(BASELINE), json(current)))
                .containsExactlyInAnyOrder(
                        "amount: type integer became [integer, null]", "id: format uuid became none");
    }

    @Test
    void aRequiredFieldMustStayRequired() {
        String current = BASELINE.replace("\"required\": [\"id\", \"amount\", \"lines\"]", "\"required\": [\"id\", \"lines\"]");

        assertThat(SchemaCompatibility.breakingChanges(json(BASELINE), json(current)))
                .containsExactly("amount: no longer required");
    }

    @Test
    void nestedFieldsAreCheckedInObjectsAndArrayItems() {
        String current = BASELINE.replace("\"side\": {\"type\": \"string\"}", "\"side\": {\"type\": \"integer\"}");

        assertThat(SchemaCompatibility.breakingChanges(json(BASELINE), json(current)))
                .containsExactly("lines[].side: type string became integer");
    }

    private static JsonNode json(String text) {
        return JsonMapper.builder().build().readTree(text);
    }
}
