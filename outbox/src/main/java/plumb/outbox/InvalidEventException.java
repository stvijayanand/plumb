package plumb.outbox;

/**
 * An event the outbox refuses to append (ADR 0009, #126): its payload breaks the JSON Schema of its
 * type and schema version, or no schema exists for them. It is a bug in the writer, not a runtime
 * condition, so it rolls back the caller's transaction like any other unchecked exception.
 */
public class InvalidEventException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    InvalidEventException(String message) {
        super(message);
    }
}
