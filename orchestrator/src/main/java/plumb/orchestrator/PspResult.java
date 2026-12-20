package plumb.orchestrator;

import java.time.Duration;
import java.util.List;

/**
 * What a PSP call returned (ADR 0008). Calls never throw for PSP behaviour: every answer, a
 * timeout included, is one of these.
 */
sealed interface PspResult {

    /** It happened: authorized, captured, voided, refunded. */
    record Completed(PspFact fact) implements PspResult {}

    /** It started: ACH processing, ACH refund pending. Completion arrives as a fact. */
    record Pending(PspFact fact) implements PspResult {}

    /** The payer must act first, e.g. authenticate (step-up). */
    record ActionRequired(String nextAction) implements PspResult {}

    /** A business decline; soft may be tried again, hard may not. */
    record Declined(boolean soft, String pspCode) implements PspResult {}

    /** Nothing ran: an invalid request or the wrong state at the PSP. */
    record Rejected(String reason) implements PspResult {}

    /** Nothing ran; resend with the same key after {@code after}. */
    record NotExecutedRetry(Duration after) implements PspResult {}

    /** No answer that says what happened: a timeout, a reset, a 5xx. */
    record Unknown(String detail) implements PspResult {}

    /** A query found no record of the attempt. */
    record NoRecord() implements PspResult {}

    /**
     * A query found the payment (or the refund), in {@code state} at the PSP, with every fact the
     * PSP has given about it so far, in order (#119): the same facts, event ids and times its
     * calls' answers and webhooks carry. A payment's facts leave out its refunds'.
     */
    record Found(String state, List<PspFact> facts) implements PspResult {

        public Found {
            facts = List.copyOf(facts);
        }
    }
}
