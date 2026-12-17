package plumb.orchestrator;

/**
 * Every call to a PSP (ADR 0008): operations shaped by the payment state machine, not by any
 * vendor. Each call names the PSP its attempt is pinned to, and an adapter sends it with its PSP
 * idempotency key, {@link PspKey}: {@code <attempt id>:<operation>} (ADR 0007), so a resend for
 * the same attempt executes at most once at the PSP. The
 * operations so far are the card's authorize, capture and void; ACH, refunds and queries come
 * with their tickets.
 */
interface PspGateway {

    /** A PSP idempotency key: {@code <attempt id>:<operation>}. */
    record PspKey(String value) {

        static PspKey of(String attemptId, String operation) {
            return new PspKey(attemptId + ":" + operation);
        }
    }

    /**
     * Card authorize, keyed {@code <attempt id>:authorize}; with {@code authenticate}, the PSP
     * authenticates the payer (step-up).
     */
    PspResult authorize(String psp, String attemptId, long amount, String cardToken, boolean authenticate);

    /** Card capture of {@code amount}, up to the authorized amount, keyed {@code <attempt id>:capture}. */
    PspResult capture(String psp, String attemptId, long amount);

    /** Card void of the whole authorization, before any capture, keyed {@code <attempt id>:void}. */
    PspResult voidAuthorization(String psp, String attemptId);
}
