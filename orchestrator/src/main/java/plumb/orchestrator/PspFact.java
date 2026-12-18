package plumb.orchestrator;

import java.time.Instant;
import java.util.Objects;

/**
 * A PSP fact: something that has already happened to a payment at the PSP, from a call's answer
 * or a webhook. Never called an event (glossary).
 *
 * @param psp the PSP that reported it
 * @param eventId the PSP's id for it, unique per PSP
 * @param type what happened, e.g. {@code authorized}, {@code captured}
 * @param attemptId the attempt it is about
 * @param pspReference the PSP's reference for the payment
 * @param amount the amount of this change, in cents
 * @param occurredAt when it happened, on the simulated clock
 * @param pspCode the Nacha return code of an ACH <i>debit failed</i> or <i>return</i>, e.g. {@code
 *     R29}; else null
 * @param returnCategory the category ADR 0008 normalises that code to: {@code unauthorized}
 *     (revokes the mandate), {@code insufficient_funds} or {@code other}; else null
 */
record PspFact(
        String psp,
        String eventId,
        String type,
        String attemptId,
        String pspReference,
        long amount,
        Instant occurredAt,
        String pspCode,
        String returnCategory) {

    static final String AUTHORIZED = "authorized";
    /** The payer failed step up, or abandoned it and the PSP gave up: nothing was authorized. */
    static final String AUTHENTICATION_FAILED = "authentication_failed";
    static final String CAPTURED = "captured";
    static final String VOIDED = "voided";
    static final String EXPIRED = "expired";
    static final String DEBIT_PROCESSING = "debit_processing";
    static final String DEBIT_SUCCEEDED = "debit_succeeded";
    static final String DEBIT_FAILED = "debit_failed";
    static final String CANCELED = "canceled";
    static final String RETURN = "return";

    /** The return category of a code that says the payer never authorized the debit. */
    static final String UNAUTHORIZED = "unauthorized";

    PspFact {
        Objects.requireNonNull(psp, "psp");
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(attemptId, "attemptId");
        Objects.requireNonNull(occurredAt, "occurredAt");
    }

    /** Whether this is an ACH failure or return whose code says the payer never authorized it. */
    boolean unauthorized() {
        return UNAUTHORIZED.equals(returnCategory);
    }
}
