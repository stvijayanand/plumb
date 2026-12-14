package plumb.pspsimulator;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;

/**
 * A PSP fact: something that has already happened to a payment or refund, as a webhook body and
 * in the answer of the call that caused it. Never called an event (glossary).
 *
 * @param psp the instance's name
 * @param eventId unique within the instance's process, across resets
 * @param type a {@link FactType}'s wire name
 * @param attemptId Plumb's attempt id of the payment
 * @param refundId Plumb's refund id, for refund facts only
 * @param pspReference the payment's PSP reference, or the refund's for refund facts
 * @param amount the amount of this change, in cents
 * @param paymentAmount the payment's authorized (card) or debit (ACH) amount
 * @param capturedAmount the payment's captured amount after this change (card)
 * @param refundedAmount the payment's refunded amount after this change
 * @param pspCode the Nacha return code, on debit failed and return facts only
 * @param returnCategory the code's category (insufficient_funds, unauthorized or other), with it
 * @param occurredAt when it happened, on the simulated clock
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
record Fact(
        String psp,
        String eventId,
        String type,
        String attemptId,
        String refundId,
        String pspReference,
        long amount,
        long paymentAmount,
        long capturedAmount,
        long refundedAmount,
        String pspCode,
        String returnCategory,
        String currency,
        Instant occurredAt) {}
