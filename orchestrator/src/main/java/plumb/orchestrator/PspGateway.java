package plumb.orchestrator;

/**
 * Every call to a PSP (ADR 0008): operations shaped by the payment state machine, not by any
 * vendor. Each call names the PSP its attempt is pinned to, and an adapter sends it with its PSP
 * idempotency key, {@link PspKey}: {@code <attempt id>:<operation>} (ADR 0007), so a resend for
 * the same attempt executes at most once at the PSP; a refund's is {@code <refund id>:refund}. The
 * operations so far are the card's authorize, capture and void, ACH submit and cancel, refund (both
 * methods), and the payment and refund status queries.
 */
interface PspGateway {

    /** A PSP idempotency key: {@code <attempt id>:<operation>}. */
    record PspKey(String value) {

        static PspKey of(String attemptId, String operation) {
            return new PspKey(attemptId + ":" + operation);
        }

        /** A refund's PSP key: {@code <refund id>:refund}. */
        static PspKey refund(String refundId) {
            return new PspKey(refundId + ":refund");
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

    /**
     * ACH submit: authorize and capture in one, keyed {@code <attempt id>:submit}. The PSP accepts
     * it as {@link PspResult.Pending} <i>debit processing</i>; success or failure follows as a fact.
     */
    PspResult submitAch(String psp, String attemptId, long amount, String bankAccountToken);

    /**
     * ACH cancel of a debit still processing, keyed {@code <attempt id>:cancel}: {@link
     * PspResult.Completed} <i>canceled</i>, or {@link PspResult.Rejected} {@value
     * #TOO_LATE_TO_CANCEL} once the PSP has locked the debit.
     */
    PspResult cancelAch(String psp, String attemptId);

    /**
     * Refund of {@code amount} of the payment {@code attemptId} captured, keyed {@code <refund
     * id>:refund}: a card refund is {@link PspResult.Completed} <i>refund succeeded</i>, an ACH
     * refund {@link PspResult.Pending} <i>refund pending</i>, its success following as a fact.
     */
    PspResult refund(String psp, String refundId, String attemptId, long amount);

    /**
     * The refund status query, by Plumb's refund id: {@link PspResult.Found} with the refund's state
     * at the PSP and its facts so far, {@link PspResult.NoRecord} if the PSP has none, or {@link
     * PspResult.Unknown}.
     */
    PspResult queryRefund(String psp, String refundId);

    /**
     * The status query, by Plumb's attempt id: {@link PspResult.Found} with the payment's state at
     * the PSP and its facts so far (its refunds' left out), {@link PspResult.NoRecord} if the PSP
     * has none, or {@link PspResult.Unknown}.
     */
    PspResult queryPayment(String psp, String attemptId);

    /** Why the PSP rejects an ACH cancel it can no longer act on. */
    String TOO_LATE_TO_CANCEL = "too_late_to_cancel";
}
