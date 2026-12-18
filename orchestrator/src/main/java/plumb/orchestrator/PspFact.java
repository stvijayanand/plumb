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
 */
record PspFact(
        String psp,
        String eventId,
        String type,
        String attemptId,
        String pspReference,
        long amount,
        Instant occurredAt) {

    static final String AUTHORIZED = "authorized";
    static final String CAPTURED = "captured";
    static final String VOIDED = "voided";
    static final String EXPIRED = "expired";

    PspFact {
        Objects.requireNonNull(psp, "psp");
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(attemptId, "attemptId");
        Objects.requireNonNull(occurredAt, "occurredAt");
    }
}
