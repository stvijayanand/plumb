package plumb.outbox;

/** A relay run that failed, so its batch was rolled back and is sent again next time. */
public class OutboxRelayException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    OutboxRelayException(String message, Throwable cause) {
        super(message, cause);
    }
}
