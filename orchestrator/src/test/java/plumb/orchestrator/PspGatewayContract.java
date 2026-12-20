package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The {@link PspGateway} contract suite (ADR 0008): what every adapter must do, written against the
 * interface only, so the simulator adapter and, in phase 5, the Stripe test-mode adapter run it
 * unchanged. A subclass supplies the adapter under test and how to drive the PSP behind it, as a
 * {@link PspUnderTest}; it adds no assertions.
 *
 * <p>Every call that ran is resent with the same key and must return the original result, fact
 * and event id included, without running again (failure-mode row 19).
 */
abstract class PspGatewayContract {

    static final long AMOUNT = 10_000;

    /**
     * The adapter under test and the PSP behind it. A behaviour the PSP can't produce on demand
     * (a timeout, say, in a sandbox) is an empty token, and the tests that need it are skipped:
     * listed, not faked.
     */
    interface PspUnderTest {

        PspGateway gateway();

        /** The PSP's name, as calls name it and its facts carry it. */
        String name();

        /** A card that authorizes and captures. */
        String card();

        /** A card whose authorize is declined, soft. */
        String cardSoftDecline();

        /** A card whose authorize is declined, hard. */
        String cardHardDecline();

        /**
         * A card whose first call of {@code operation} (authorize, capture, void, refund) runs at
         * the PSP but whose answer is lost: the adapter sees no answer that says what happened.
         */
        Optional<String> cardAnswerLostOn(Operation operation);

        /** A card whose first call of {@code operation} fails without running, with no answer that says so. */
        Optional<String> cardFailsUnrunOn(Operation operation);

        /** A card whose first call of {@code operation} is refused unrun, to be resent later (rate limit). */
        Optional<String> cardNotExecutedOn(Operation operation);

        /** A card whose first call of {@code operation} stays in flight at the PSP past the adapter's timeout. */
        Optional<String> cardInFlightOn(Operation operation);

        /** A bank account whose debit succeeds. */
        String bankAccount();

        /** As {@link #cardAnswerLostOn}, for ACH submit, cancel and refund. */
        Optional<String> bankAnswerLostOn(Operation operation);

        /** As {@link #cardNotExecutedOn}, for ACH submit, cancel and refund. */
        Optional<String> bankNotExecutedOn(Operation operation);

        /**
         * The payer passes step-up for the attempt, as their bank would report it to the PSP.
         * False if the PSP can't be made to; the test is then skipped.
         */
        boolean payerPassesStepUp(String attemptId);

        /**
         * Time passes until the attempt's ACH debit, submitted just now, has succeeded at the PSP.
         * False if the PSP can't be made to; the test is then skipped.
         */
        boolean debitSucceeds(String attemptId);

        /**
         * Time passes until the attempt's ACH debit, submitted just now, can no longer be canceled.
         * False if the PSP can't be made to; the test is then skipped.
         */
        boolean cancelWindowCloses(String attemptId);

        /**
         * Whether an ACH debit, just submitted, can still be canceled: false at a PSP that settles
         * ACH at once, such as a sandbox.
         */
        boolean achCancelWindowOpensOnSubmit();
    }

    /** A PSP call a scenario can fail, by its PSP key's operation name. */
    enum Operation {
        AUTHORIZE,
        CAPTURE,
        VOID,
        SUBMIT,
        CANCEL,
        REFUND;

        /** The operation as a PSP key names it, e.g. {@code capture}. */
        String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** The adapter under test, ready for a test; the same one every time within a test. */
    abstract PspUnderTest psp();

    // --- card authorize ---------------------------------------------------------------------

    @Test
    void anAuthorizeCompletesWithAnAuthorizedFactAndItsResendReturnsTheOriginalResult() {
        PspUnderTest psp = psp();
        String attempt = newId();

        PspResult first = psp.gateway().authorize(psp.name(), attempt, AMOUNT, psp.card(), false);

        assertCompleted(first, PspFact.AUTHORIZED, attempt, AMOUNT);
        assertThat(psp.gateway().authorize(psp.name(), attempt, AMOUNT, psp.card(), false)).isEqualTo(first);
    }

    @Test
    void aSoftDeclineIsDeclinedSoftWithACodeAndItsResendReturnsTheSameDecline() {
        PspUnderTest psp = psp();
        String attempt = newId();

        PspResult first = psp.gateway().authorize(psp.name(), attempt, AMOUNT, psp.cardSoftDecline(), false);

        assertThat(first).isInstanceOfSatisfying(PspResult.Declined.class, declined -> {
            assertThat(declined.soft()).isTrue();
            assertThat(declined.pspCode()).isNotBlank();
        });
        assertThat(psp.gateway().authorize(psp.name(), attempt, AMOUNT, psp.cardSoftDecline(), false))
                .isEqualTo(first);
    }

    @Test
    void aHardDeclineIsDeclinedHardWithACodeAndItsResendReturnsTheSameDecline() {
        PspUnderTest psp = psp();
        String attempt = newId();

        PspResult first = psp.gateway().authorize(psp.name(), attempt, AMOUNT, psp.cardHardDecline(), false);

        assertThat(first).isInstanceOfSatisfying(PspResult.Declined.class, declined -> {
            assertThat(declined.soft()).isFalse();
            assertThat(declined.pspCode()).isNotBlank();
        });
        assertThat(psp.gateway().authorize(psp.name(), attempt, AMOUNT, psp.cardHardDecline(), false))
                .isEqualTo(first);
    }

    @Test
    void anAuthorizeWithAuthenticateAwaitsThePayerAndOnceTheyPassThePaymentCaptures() {
        PspUnderTest psp = psp();
        String attempt = newId();

        PspResult first = psp.gateway().authorize(psp.name(), attempt, AMOUNT, psp.card(), true);

        assertThat(first).isInstanceOfSatisfying(
                PspResult.ActionRequired.class, action -> assertThat(action.nextAction()).isNotBlank());
        assertThat(psp.gateway().authorize(psp.name(), attempt, AMOUNT, psp.card(), true)).isEqualTo(first);

        assumeTrue(psp.payerPassesStepUp(attempt), "the PSP under test can't report a payer's step-up");

        assertCompleted(psp.gateway().capture(psp.name(), attempt, AMOUNT), PspFact.CAPTURED, attempt, AMOUNT);
    }

    // --- card capture and void --------------------------------------------------------------

    @Test
    void aPartialCaptureCompletesWithACapturedFactAndItsResendReturnsTheOriginalResult() {
        PspUnderTest psp = psp();
        String attempt = authorized(psp, psp.card());

        PspResult first = psp.gateway().capture(psp.name(), attempt, 7_500);

        assertCompleted(first, PspFact.CAPTURED, attempt, 7_500);
        assertThat(psp.gateway().capture(psp.name(), attempt, 7_500)).isEqualTo(first);
    }

    @Test
    void aCaptureOfMoreThanWasAuthorizedIsRejected() {
        PspUnderTest psp = psp();
        String attempt = authorized(psp, psp.card());

        assertThat(psp.gateway().capture(psp.name(), attempt, AMOUNT + 1)).isInstanceOf(PspResult.Rejected.class);
    }

    @Test
    void aVoidCompletesWithAVoidedFactAndItsResendReturnsTheOriginalResult() {
        PspUnderTest psp = psp();
        String attempt = authorized(psp, psp.card());

        PspResult first = psp.gateway().voidAuthorization(psp.name(), attempt);

        assertCompleted(first, PspFact.VOIDED, attempt);
        assertThat(psp.gateway().voidAuthorization(psp.name(), attempt)).isEqualTo(first);
    }

    @Test
    void aVoidAfterCaptureIsRejectedAndTheCaptureStands() {
        PspUnderTest psp = psp();
        String attempt = captured(psp, psp.card());

        assertThat(psp.gateway().voidAuthorization(psp.name(), attempt)).isInstanceOf(PspResult.Rejected.class);
        assertCompleted(
                psp.gateway().refund(psp.name(), newId(), attempt, AMOUNT), PspFact.REFUND_SUCCEEDED, attempt, AMOUNT);
    }

    @Test
    void aCaptureForAnAttemptThePspHasNeverSeenIsRejected() {
        PspUnderTest psp = psp();

        assertThat(psp.gateway().capture(psp.name(), newId(), AMOUNT)).isInstanceOf(PspResult.Rejected.class);
    }

    // --- card refund ------------------------------------------------------------------------

    @Test
    void aCardRefundCompletesWithARefundSucceededFactAndItsResendReturnsTheOriginalResult() {
        PspUnderTest psp = psp();
        String attempt = captured(psp, psp.card());
        String refund = newId();

        PspResult first = psp.gateway().refund(psp.name(), refund, attempt, 4_000);

        PspFact fact = assertCompleted(first, PspFact.REFUND_SUCCEEDED, attempt, 4_000);
        assertThat(fact.refundId()).isEqualTo(refund);
        assertThat(psp.gateway().refund(psp.name(), refund, attempt, 4_000)).isEqualTo(first);
    }

    @Test
    void aResentRefundRunsOnceSoTheRestOfTheCaptureCanStillBeRefunded() {
        PspUnderTest psp = psp();
        String attempt = captured(psp, psp.card());
        String refund = newId();

        psp.gateway().refund(psp.name(), refund, attempt, 6_000);
        psp.gateway().refund(psp.name(), refund, attempt, 6_000);

        // Had the resend run, 12 000 of 10 000 would be refunded and this would be rejected.
        assertCompleted(
                psp.gateway().refund(psp.name(), newId(), attempt, 4_000), PspFact.REFUND_SUCCEEDED, attempt, 4_000);
        assertThat(psp.gateway().refund(psp.name(), newId(), attempt, 1)).isInstanceOf(PspResult.Rejected.class);
    }

    @Test
    void aRefundBeforeCaptureIsRejected() {
        PspUnderTest psp = psp();
        String attempt = authorized(psp, psp.card());

        assertThat(psp.gateway().refund(psp.name(), newId(), attempt, AMOUNT)).isInstanceOf(PspResult.Rejected.class);
    }

    // --- ACH --------------------------------------------------------------------------------

    @Test
    void anAchSubmitIsPendingWithADebitProcessingFactAndItsResendReturnsTheOriginalResult() {
        PspUnderTest psp = psp();
        String attempt = newId();

        PspResult first = psp.gateway().submitAch(psp.name(), attempt, AMOUNT, psp.bankAccount());

        assertPending(first, PspFact.DEBIT_PROCESSING, attempt, AMOUNT);
        assertThat(psp.gateway().submitAch(psp.name(), attempt, AMOUNT, psp.bankAccount())).isEqualTo(first);
    }

    @Test
    void anAchCancelCompletesWithACanceledFactAndItsResendReturnsTheOriginalResult() {
        PspUnderTest psp = psp();
        assumeTrue(psp.achCancelWindowOpensOnSubmit(), "the PSP under test settles ACH at once");
        String attempt = submitted(psp, psp.bankAccount());

        PspResult first = psp.gateway().cancelAch(psp.name(), attempt);

        assertCompleted(first, PspFact.CANCELED, attempt);
        assertThat(psp.gateway().cancelAch(psp.name(), attempt)).isEqualTo(first);
    }

    @Test
    void anAchCancelOnceTheDebitIsLockedIsRejectedTooLateToCancel() {
        PspUnderTest psp = psp();
        String attempt = submitted(psp, psp.bankAccount());

        assumeTrue(psp.cancelWindowCloses(attempt), "the PSP under test can't be made to lock a debit");

        assertThat(psp.gateway().cancelAch(psp.name(), attempt))
                .isEqualTo(new PspResult.Rejected(PspGateway.TOO_LATE_TO_CANCEL));
    }

    @Test
    void anAchRefundIsPendingWithARefundPendingFactAndItsResendReturnsTheOriginalResult() {
        PspUnderTest psp = psp();
        String attempt = submitted(psp, psp.bankAccount());
        assumeTrue(psp.debitSucceeds(attempt), "the PSP under test can't be made to settle a debit");
        String refund = newId();

        PspResult first = psp.gateway().refund(psp.name(), refund, attempt, AMOUNT);

        PspFact fact = assertPending(first, PspFact.REFUND_PENDING, attempt, AMOUNT);
        assertThat(fact.refundId()).isEqualTo(refund);
        assertThat(psp.gateway().refund(psp.name(), refund, attempt, AMOUNT)).isEqualTo(first);
        assertThat(psp.gateway().queryRefund(psp.name(), refund)).isInstanceOf(PspResult.Found.class);
    }

    @Test
    void anAchSubmitWhoseAnswerIsLostIsUnknownAndItsResendReturnsWhatRanWithoutRunningAgain() {
        PspUnderTest psp = psp();
        String bankAccount = token(psp.bankAnswerLostOn(Operation.SUBMIT));
        String attempt = newId();

        assertThat(psp.gateway().submitAch(psp.name(), attempt, AMOUNT, bankAccount))
                .isInstanceOf(PspResult.Unknown.class);

        PspResult resent = psp.gateway().submitAch(psp.name(), attempt, AMOUNT, bankAccount);
        assertPending(resent, PspFact.DEBIT_PROCESSING, attempt, AMOUNT);
        assertThat(psp.gateway().submitAch(psp.name(), attempt, AMOUNT, bankAccount)).isEqualTo(resent);
    }

    @Test
    void anAchCancelWhoseAnswerIsLostIsUnknownAndItsResendReturnsWhatRanWithoutRunningAgain() {
        PspUnderTest psp = psp();
        assumeTrue(psp.achCancelWindowOpensOnSubmit(), "the PSP under test settles ACH at once");
        String attempt = submitted(psp, token(psp.bankAnswerLostOn(Operation.CANCEL)));

        assertThat(psp.gateway().cancelAch(psp.name(), attempt)).isInstanceOf(PspResult.Unknown.class);

        PspResult resent = psp.gateway().cancelAch(psp.name(), attempt);
        assertCompleted(resent, PspFact.CANCELED, attempt);
        assertThat(psp.gateway().cancelAch(psp.name(), attempt)).isEqualTo(resent);
    }

    @Test
    void anAchRefundWhoseAnswerIsLostIsUnknownAndItsResendReturnsWhatRanWithoutRunningAgain() {
        PspUnderTest psp = psp();
        String attempt = submitted(psp, token(psp.bankAnswerLostOn(Operation.REFUND)));
        assumeTrue(psp.debitSucceeds(attempt), "the PSP under test can't be made to settle a debit");
        String refund = newId();

        assertThat(psp.gateway().refund(psp.name(), refund, attempt, AMOUNT)).isInstanceOf(PspResult.Unknown.class);

        PspResult resent = psp.gateway().refund(psp.name(), refund, attempt, AMOUNT);
        assertPending(resent, PspFact.REFUND_PENDING, attempt, AMOUNT);
        assertThat(psp.gateway().refund(psp.name(), refund, attempt, AMOUNT)).isEqualTo(resent);
    }

    @Test
    void aRateLimitedAchSubmitIsNotExecutedAndItsResendRunsIt() {
        PspUnderTest psp = psp();
        String bankAccount = token(psp.bankNotExecutedOn(Operation.SUBMIT));
        String attempt = newId();

        assertThat(psp.gateway().submitAch(psp.name(), attempt, AMOUNT, bankAccount))
                .isInstanceOfSatisfying(
                        PspResult.NotExecutedRetry.class, r -> assertThat(r.after()).isPositive());
        assertThat(psp.gateway().queryPayment(psp.name(), attempt)).isInstanceOf(PspResult.NoRecord.class);

        assertPending(
                psp.gateway().submitAch(psp.name(), attempt, AMOUNT, bankAccount),
                PspFact.DEBIT_PROCESSING,
                attempt,
                AMOUNT);
    }

    // --- unknown outcomes -------------------------------------------------------------------

    @Test
    void anAuthorizeWhoseAnswerIsLostIsUnknownAndItsResendReturnsWhatRanWithoutRunningAgain() {
        PspUnderTest psp = psp();
        String card = token(psp.cardAnswerLostOn(Operation.AUTHORIZE));
        String attempt = newId();

        assertThat(psp.gateway().authorize(psp.name(), attempt, AMOUNT, card, false))
                .isInstanceOf(PspResult.Unknown.class);
        assertThat(psp.gateway().queryPayment(psp.name(), attempt)).isInstanceOf(PspResult.Found.class);

        PspResult resent = psp.gateway().authorize(psp.name(), attempt, AMOUNT, card, false);
        assertCompleted(resent, PspFact.AUTHORIZED, attempt, AMOUNT);
        assertThat(psp.gateway().authorize(psp.name(), attempt, AMOUNT, card, false)).isEqualTo(resent);
    }

    @Test
    void aCaptureWhoseAnswerIsLostIsUnknownAndItsResendReturnsWhatRanWithoutRunningAgain() {
        PspUnderTest psp = psp();
        String attempt = authorized(psp, token(psp.cardAnswerLostOn(Operation.CAPTURE)));

        assertThat(psp.gateway().capture(psp.name(), attempt, AMOUNT)).isInstanceOf(PspResult.Unknown.class);

        PspResult resent = psp.gateway().capture(psp.name(), attempt, AMOUNT);
        assertCompleted(resent, PspFact.CAPTURED, attempt, AMOUNT);
        assertThat(psp.gateway().capture(psp.name(), attempt, AMOUNT)).isEqualTo(resent);
    }

    @Test
    void aVoidWhoseAnswerIsLostIsUnknownAndItsResendReturnsWhatRanWithoutRunningAgain() {
        PspUnderTest psp = psp();
        String attempt = authorized(psp, token(psp.cardAnswerLostOn(Operation.VOID)));

        assertThat(psp.gateway().voidAuthorization(psp.name(), attempt)).isInstanceOf(PspResult.Unknown.class);

        PspResult resent = psp.gateway().voidAuthorization(psp.name(), attempt);
        assertCompleted(resent, PspFact.VOIDED, attempt);
        assertThat(psp.gateway().voidAuthorization(psp.name(), attempt)).isEqualTo(resent);
    }

    @Test
    void aCardRefundWhoseAnswerIsLostIsUnknownAndItsResendRunsNoSecondRefund() {
        PspUnderTest psp = psp();
        String attempt = captured(psp, token(psp.cardAnswerLostOn(Operation.REFUND)));
        String refund = newId();

        assertThat(psp.gateway().refund(psp.name(), refund, attempt, 6_000)).isInstanceOf(PspResult.Unknown.class);
        assertThat(psp.gateway().queryRefund(psp.name(), refund)).isInstanceOf(PspResult.Found.class);

        PspResult resent = psp.gateway().refund(psp.name(), refund, attempt, 6_000);
        assertCompleted(resent, PspFact.REFUND_SUCCEEDED, attempt, 6_000);
        assertThat(psp.gateway().refund(psp.name(), refund, attempt, 6_000)).isEqualTo(resent);
        // Had a resend run, more than the capture would be refunded and this would be rejected.
        // Unknown here says nothing about that, so a lost answer is resent, with the same key.
        String rest = newId();
        PspResult restResult = psp.gateway().refund(psp.name(), rest, attempt, 4_000);
        if (restResult instanceof PspResult.Unknown) {
            restResult = psp.gateway().refund(psp.name(), rest, attempt, 4_000);
        }
        assertCompleted(restResult, PspFact.REFUND_SUCCEEDED, attempt, 4_000);
    }

    @Test
    void anAuthorizeThatFailedUnrunIsUnknownThePspHasNoRecordAndItsResendRunsIt() {
        PspUnderTest psp = psp();
        String card = token(psp.cardFailsUnrunOn(Operation.AUTHORIZE));
        String attempt = newId();

        assertThat(psp.gateway().authorize(psp.name(), attempt, AMOUNT, card, false))
                .isInstanceOf(PspResult.Unknown.class);
        assertThat(psp.gateway().queryPayment(psp.name(), attempt)).isInstanceOf(PspResult.NoRecord.class);

        assertCompleted(
                psp.gateway().authorize(psp.name(), attempt, AMOUNT, card, false), PspFact.AUTHORIZED, attempt, AMOUNT);
    }

    // --- not executed -----------------------------------------------------------------------

    @Test
    void aRateLimitedAuthorizeIsNotExecutedAndItsResendRunsIt() {
        PspUnderTest psp = psp();
        String card = token(psp.cardNotExecutedOn(Operation.AUTHORIZE));
        String attempt = newId();

        assertThat(psp.gateway().authorize(psp.name(), attempt, AMOUNT, card, false))
                .isInstanceOfSatisfying(
                        PspResult.NotExecutedRetry.class, r -> assertThat(r.after()).isPositive());
        assertThat(psp.gateway().queryPayment(psp.name(), attempt)).isInstanceOf(PspResult.NoRecord.class);

        assertCompleted(
                psp.gateway().authorize(psp.name(), attempt, AMOUNT, card, false), PspFact.AUTHORIZED, attempt, AMOUNT);
    }

    @Test
    void aResendWhileTheFirstCallIsStillInFlightIsNotExecutedAndTheCallRunsOnce() throws InterruptedException {
        PspUnderTest psp = psp();
        String attempt = authorized(psp, token(psp.cardInFlightOn(Operation.CAPTURE)));

        assertThat(psp.gateway().capture(psp.name(), attempt, AMOUNT)).isInstanceOf(PspResult.Unknown.class);
        PspResult resent = psp.gateway().capture(psp.name(), attempt, AMOUNT);
        assertThat(resent).isInstanceOf(PspResult.NotExecutedRetry.class);

        Instant giveUp = Instant.now().plus(Duration.ofSeconds(30));
        while (resent instanceof PspResult.NotExecutedRetry(Duration after) && Instant.now().isBefore(giveUp)) {
            Thread.sleep(after.toMillis());
            resent = psp.gateway().capture(psp.name(), attempt, AMOUNT);
        }
        assertCompleted(resent, PspFact.CAPTURED, attempt, AMOUNT);
        assertThat(psp.gateway().capture(psp.name(), attempt, AMOUNT)).isEqualTo(resent);
    }

    // --- queries ----------------------------------------------------------------------------

    @Test
    void aPaymentQueryFindsAPaymentThePspHas() {
        PspUnderTest psp = psp();
        String attempt = captured(psp, psp.card());

        assertThat(psp.gateway().queryPayment(psp.name(), attempt)).isInstanceOfSatisfying(
                PspResult.Found.class, found -> assertThat(found.state()).isNotBlank());
    }

    /**
     * #119: a query also answers every fact the PSP has given about the payment so far, in order,
     * equal to the facts the calls' answers carried, so a fact whose webhook was lost can be
     * recovered with its own event id and time. A refund's facts are its refund query's.
     */
    @Test
    void aPaymentQueryAnswersThePaymentsFactsSoFarAsTheCallsGaveThem() {
        PspUnderTest psp = psp();
        String attempt = newId();
        PspResult authorized = psp.gateway().authorize(psp.name(), attempt, AMOUNT, psp.card(), false);
        PspResult captured = psp.gateway().capture(psp.name(), attempt, AMOUNT);
        psp.gateway().refund(psp.name(), newId(), attempt, 1_000);

        assertThat(psp.gateway().queryPayment(psp.name(), attempt)).isInstanceOfSatisfying(
                PspResult.Found.class,
                found -> assertThat(found.facts()).containsExactly(
                        ((PspResult.Completed) authorized).fact(), ((PspResult.Completed) captured).fact()));
    }

    @Test
    void aRefundQueryAnswersTheRefundsFactsSoFar() {
        PspUnderTest psp = psp();
        String attempt = captured(psp, psp.card());
        String refund = newId();
        PspResult refunded = psp.gateway().refund(psp.name(), refund, attempt, AMOUNT);

        assertThat(psp.gateway().queryRefund(psp.name(), refund)).isInstanceOfSatisfying(
                PspResult.Found.class,
                found -> assertThat(found.facts()).containsExactly(((PspResult.Completed) refunded).fact()));
    }

    @Test
    void aPaymentQueryForAnAttemptThePspHasNeverSeenIsNoRecord() {
        PspUnderTest psp = psp();

        assertThat(psp.gateway().queryPayment(psp.name(), newId())).isInstanceOf(PspResult.NoRecord.class);
    }

    @Test
    void aRefundQueryFindsARefundThePspHas() {
        PspUnderTest psp = psp();
        String attempt = captured(psp, psp.card());
        String refund = newId();
        psp.gateway().refund(psp.name(), refund, attempt, AMOUNT);

        assertThat(psp.gateway().queryRefund(psp.name(), refund)).isInstanceOfSatisfying(
                PspResult.Found.class, found -> assertThat(found.state()).isNotBlank());
    }

    @Test
    void aRefundQueryForARefundThePspHasNeverSeenIsNoRecord() {
        PspUnderTest psp = psp();

        assertThat(psp.gateway().queryRefund(psp.name(), newId())).isInstanceOf(PspResult.NoRecord.class);
    }

    // --- helpers ----------------------------------------------------------------------------

    static String newId() {
        return UUID.randomUUID().toString();
    }

    /** The token for a behaviour; the test is skipped if the PSP can't produce it. */
    static String token(Optional<String> token) {
        assumeTrue(token.isPresent(), "the PSP under test can't produce this behaviour on demand");
        return token.get();
    }

    /** A new attempt, authorized for {@link #AMOUNT} with this card. */
    String authorized(PspUnderTest psp, String card) {
        String attempt = newId();
        assertCompleted(
                psp.gateway().authorize(psp.name(), attempt, AMOUNT, card, false), PspFact.AUTHORIZED, attempt, AMOUNT);
        return attempt;
    }

    /** A new attempt, its ACH debit for {@link #AMOUNT} from this bank account submitted. */
    String submitted(PspUnderTest psp, String bankAccount) {
        String attempt = newId();
        assertPending(
                psp.gateway().submitAch(psp.name(), attempt, AMOUNT, bankAccount),
                PspFact.DEBIT_PROCESSING,
                attempt,
                AMOUNT);
        return attempt;
    }

    /** A new attempt, authorized and captured for {@link #AMOUNT} with this card. */
    String captured(PspUnderTest psp, String card) {
        String attempt = authorized(psp, card);
        assertCompleted(psp.gateway().capture(psp.name(), attempt, AMOUNT), PspFact.CAPTURED, attempt, AMOUNT);
        return attempt;
    }

    /** The fact of a {@link PspResult.Completed} of this type, about this attempt, of this amount. */
    PspFact assertCompleted(PspResult result, String type, String attemptId, long amount) {
        PspFact fact = assertCompleted(result, type, attemptId);
        assertThat(fact.amount()).isEqualTo(amount);
        return fact;
    }

    /** The fact of a {@link PspResult.Completed} of this type, about this attempt. */
    PspFact assertCompleted(PspResult result, String type, String attemptId) {
        assertThat(result).isInstanceOf(PspResult.Completed.class);
        PspFact fact = ((PspResult.Completed) result).fact();
        assertThat(fact.psp()).isEqualTo(psp().name());
        assertThat(fact.type()).isEqualTo(type);
        assertThat(fact.attemptId()).isEqualTo(attemptId);
        assertThat(fact.eventId()).isNotBlank();
        return fact;
    }

    /** The fact of a {@link PspResult.Pending} of this type, about this attempt, of this amount. */
    PspFact assertPending(PspResult result, String type, String attemptId, long amount) {
        assertThat(result).isInstanceOf(PspResult.Pending.class);
        PspFact fact = ((PspResult.Pending) result).fact();
        assertFact(fact, type, attemptId, amount);
        return fact;
    }

    private void assertFact(PspFact fact, String type, String attemptId, long amount) {
        assertThat(fact.psp()).isEqualTo(psp().name());
        assertThat(fact.type()).isEqualTo(type);
        assertThat(fact.attemptId()).isEqualTo(attemptId);
        assertThat(fact.amount()).isEqualTo(amount);
        assertThat(fact.eventId()).isNotBlank();
    }
}
