package plumb.orchestrator;

/**
 * A mutating endpoint's answer: status and JSON body; a retryable one tells the client to retry
 * after a second.
 */
record Reply(int status, String body, boolean retryable) {

    Reply(int status, String body) {
        this(status, body, false);
    }
}
