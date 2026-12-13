package plumb.pspsimulator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import plumb.pspsimulator.SimulatorInstance.Response;

/**
 * Every failure scenario on every operation: what the first call sees, what a query then shows,
 * and that a resend with the same key gets the true outcome.
 */
class ScenariosTest extends SharedSimulatorTest {

    /**
     * One operation under test.
     *
     * @param prefix the token prefix (card_ or bank_)
     * @param operation the operation's name in tokens
     * @param trueStatus the status of its true outcome
     * @param factType the PSP fact it emits
     * @param appliedState the payment state (or refund state) a query shows once it's applied
     */
    record Op(String prefix, String operation, int trueStatus, String factType, String appliedState) {

        boolean isRefund() {
            return operation.equals("refund");
        }

        boolean createsThePayment() {
            return operation.equals("authorize") || operation.equals("submit");
        }

        @Override
        public String toString() {
            return prefix + operation;
        }
    }

    static Stream<Op> operations() {
        return Stream.of(
                new Op("card_", "authorize", 200, "authorized", "authorized"),
                new Op("card_", "capture", 200, "captured", "captured"),
                new Op("card_", "void", 200, "voided", "voided"),
                new Op("card_", "refund", 200, "refund_succeeded", "succeeded"),
                new Op("bank_", "submit", 202, "debit_processing", "processing"),
                new Op("bank_", "cancel", 200, "canceled", "canceled"),
                new Op("bank_", "refund", 202, "refund_pending", "pending"));
    }

    /** One payment with a scenario token, brought to just before the operation under test. */
    private final class Subject {
        final Op op;
        final String token;
        final String attempt = attempt();
        final String refund = refundId();
        final String stateBefore;

        Subject(Op op, String behaviour) {
            this.op = op;
            this.token = op.prefix() + behaviour + op.operation();
            this.stateBefore = prepare();
        }

        /**
         * Runs the steps before the operation, with their own keys, and checks they succeed: the
         * scenario applies to the operation under test only. Returns the payment's state then.
         */
        private String prepare() {
            switch (op.toString()) {
                case "card_authorize", "bank_submit" -> {
                    return null;
                }
                case "card_capture", "card_void" -> ok(psp.authorize(attempt, 10_000, token));
                case "card_refund" -> {
                    ok(psp.authorize(attempt, 10_000, token));
                    ok(psp.capture(attempt, 10_000));
                }
                case "bank_cancel" -> ok(psp.submit(attempt, 10_000, token));
                case "bank_refund" -> {
                    ok(psp.submit(attempt, 10_000, token));
                    psp.advance("P3D");
                }
                default -> throw new IllegalArgumentException(op.toString());
            }
            return psp.payment(attempt).text("payment", "state");
        }

        Response call() {
            return switch (op.toString()) {
                case "card_authorize" -> psp.authorize(attempt, 10_000, token);
                case "card_capture" -> psp.capture(attempt, 10_000);
                case "card_void" -> psp.voidPayment(attempt);
                case "bank_submit" -> psp.submit(attempt, 10_000, token);
                case "bank_cancel" -> psp.cancel(attempt);
                case "card_refund", "bank_refund" -> psp.refund(refund, attempt, 10_000);
                default -> throw new IllegalArgumentException(op.toString());
            };
        }

        /** What a query shows: the refund's state, the payment's state, or null for no record. */
        String queried() {
            Response r = op.isRefund() ? psp.refundStatus(refund) : psp.payment(attempt);
            if (r.status() == 404) {
                assertThat(r.text("error")).isEqualTo("no_record");
                return null;
            }
            return r.text(op.isRefund() ? "refund" : "payment", "state");
        }

        void assertApplied() {
            assertThat(queried()).isEqualTo(op.appliedState());
        }

        void assertNotApplied() {
            assertThat(queried()).isEqualTo(op.isRefund() || op.createsThePayment() ? null : stateBefore);
        }

        long factsEmitted() {
            return psp.facts(attempt).stream()
                    .filter(f -> f.path("fact").path("type").asString().equals(op.factType()))
                    .count();
        }

        /** A resend with the same key gets the true outcome, applied once. */
        void assertResendGetsTheTrueOutcome() {
            Response resend = call();
            assertThat(resend.status()).isEqualTo(op.trueStatus());
            assertThat(resend.text("fact", "type")).isEqualTo(op.factType());
            assertApplied();
            assertThat(factsEmitted()).isEqualTo(1);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("operations")
    void timeoutAfterSuccess(Op op) {
        Subject s = new Subject(op, "timeout_after_");

        assertThat(s.call().timedOut()).isTrue();

        s.assertApplied();
        assertThat(s.factsEmitted()).isEqualTo(1);
        s.assertResendGetsTheTrueOutcome();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("operations")
    void serverErrorWithoutSideEffect(Op op) {
        Subject s = new Subject(op, "5xx_without_effect_on_");

        assertServerError(s.call());

        s.assertNotApplied();
        assertThat(s.factsEmitted()).isZero();
        s.assertResendGetsTheTrueOutcome();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("operations")
    void serverErrorWithSideEffect(Op op) {
        Subject s = new Subject(op, "5xx_with_effect_on_");

        assertServerError(s.call());

        s.assertApplied();
        s.assertResendGetsTheTrueOutcome();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("operations")
    void rateLimited(Op op) {
        Subject s = new Subject(op, "rate_limited_on_");

        Response r = s.call();

        assertThat(r.status()).isEqualTo(429);
        assertThat(r.text("error")).isEqualTo("retry_later");
        assertThat(r.text("reason")).isEqualTo("rate_limited");
        assertThat(r.headers().firstValue("Retry-After")).hasValue("1");
        s.assertNotApplied();
        s.assertResendGetsTheTrueOutcome();
    }

    @Test
    void softDecline() {
        String attempt = attempt();

        Response r = psp.authorize(attempt, 10_000, "card_soft_decline");

        assertThat(r.status()).isEqualTo(402);
        assertThat(r.text("error")).isEqualTo("declined");
        assertThat(r.text("decline")).isEqualTo("soft");
        assertThat(r.text("pspCode")).isEqualTo("insufficient_funds");
        assertThat(psp.payment(attempt).text("payment", "state")).isEqualTo("declined");
        assertThat(psp.facts(attempt)).isEmpty();
    }

    @Test
    void hardDecline() {
        String attempt = attempt();

        Response r = psp.authorize(attempt, 10_000, "card_hard_decline");

        assertThat(r.status()).isEqualTo(402);
        assertThat(r.text("decline")).isEqualTo("hard");
        assertThat(r.text("pspCode")).isEqualTo("do_not_honor");
    }

    private static void assertServerError(Response r) {
        assertThat(r.status()).isEqualTo(500);
        assertThat(r.text("error")).isEqualTo("internal_error");
    }

    private static Response ok(Response r) {
        assertThat(r.status()).as(r.body().toString()).isBetween(200, 202);
        return r;
    }
}
