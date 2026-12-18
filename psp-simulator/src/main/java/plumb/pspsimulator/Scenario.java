package plumb.pspsimulator;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * What a test token makes the simulator do. The token a payment is created with (a card token on
 * authorize, a bank account token on submit) picks its scenario for the payment's whole life.
 *
 * <p>This class is the token catalogue: the one place in code where token strings are defined.
 * The module README lists them for test authors. Token strings are an API: once published, they
 * don't change meaning.
 *
 * @param token the token string
 * @param method the payment method the token belongs to
 * @param behaviour what happens
 * @param operation the operation the behaviour applies to, or null if it applies to the payment
 * @param returnCode the Nacha code of a failing or returned debit, else null
 */
record Scenario(String token, Method method, Behaviour behaviour, Operation operation, AchReturnCode returnCode) {

    enum Behaviour {
        /** The happy path. */
        OK(false),
        /** Authorize is declined, soft: the payment may be retried. A true outcome, not a failure. */
        SOFT_DECLINE(false),
        /** Authorize is declined, hard: the payment fails. A true outcome, not a failure. */
        HARD_DECLINE(false),
        /** Every PSP fact for the payment is delivered twice with the same event id. */
        DUPLICATE_WEBHOOKS(false),
        /** The payment's first PSP fact is held back and delivered after its second. */
        OUT_OF_ORDER_WEBHOOKS(false),
        /**
         * Right after authorizing, the PSP captures the payment in full on its own: a capture Plumb
         * never asked for, the contradictory fact of failure-mode row 31.
         */
        UNREQUESTED_CAPTURE(false),
        /** The operation is applied, then the answer is held past the client's timeout. */
        TIMEOUT_AFTER(true),
        /** The operation answers 500 having done nothing. */
        ERROR_WITHOUT_EFFECT(true),
        /** The operation is applied, then answers 500. */
        ERROR_WITH_EFFECT(true),
        /** The operation answers 429 with a Retry-After, having done nothing. */
        RATE_LIMITED(true),
        /** The operation stays in flight for the hang, then is applied and answers normally. */
        IN_FLIGHT(true),
        /** The ACH debit fails before it would succeed, with a return code. A true outcome. */
        DEBIT_FAILS(false),
        /** The ACH debit succeeds, then is returned with a return code. A true outcome. */
        RETURNED_AFTER_SUCCESS(false),
        /** An ACH refund on the payment succeeds, then fails. A true outcome. */
        REFUND_FAILS_AFTER_SUCCESS(false);

        /** A failure fires on the first call for a PSP idempotency key only. */
        final boolean failure;

        Behaviour(boolean failure) {
            this.failure = failure;
        }
    }

    private static final Map<String, Scenario> CATALOGUE = new LinkedHashMap<>();

    static {
        for (Method method : Method.values()) {
            String prefix = method.tokenPrefix;
            add(prefix + "ok", method, Behaviour.OK, null);
            if (method == Method.CARD) {
                add("card_soft_decline", method, Behaviour.SOFT_DECLINE, Operation.AUTHORIZE);
                add("card_hard_decline", method, Behaviour.HARD_DECLINE, Operation.AUTHORIZE);
                add("card_unrequested_capture", method, Behaviour.UNREQUESTED_CAPTURE, null);
            }
            if (method == Method.ACH) {
                for (AchReturnCode code : AchReturnCode.values()) {
                    String c = code.name().toLowerCase(java.util.Locale.ROOT);
                    add("bank_debit_failed_" + c, method, Behaviour.DEBIT_FAILS, null, code);
                    add("bank_returned_" + c, method, Behaviour.RETURNED_AFTER_SUCCESS, null, code);
                }
                add("bank_refund_failed_after_success", method, Behaviour.REFUND_FAILS_AFTER_SUCCESS, null);
            }
            add(prefix + "duplicate_webhooks", method, Behaviour.DUPLICATE_WEBHOOKS, null);
            add(prefix + "out_of_order_webhooks", method, Behaviour.OUT_OF_ORDER_WEBHOOKS, null);
            for (Operation op : Operation.values()) {
                if (!op.appliesTo(method)) {
                    continue;
                }
                String o = op.wireName();
                add(prefix + "timeout_after_" + o, method, Behaviour.TIMEOUT_AFTER, op);
                add(prefix + "5xx_without_effect_on_" + o, method, Behaviour.ERROR_WITHOUT_EFFECT, op);
                add(prefix + "5xx_with_effect_on_" + o, method, Behaviour.ERROR_WITH_EFFECT, op);
                add(prefix + "rate_limited_on_" + o, method, Behaviour.RATE_LIMITED, op);
                add(prefix + "in_flight_on_" + o, method, Behaviour.IN_FLIGHT, op);
            }
        }
    }

    private static void add(String token, Method method, Behaviour behaviour, Operation operation) {
        add(token, method, behaviour, operation, null);
    }

    private static void add(
            String token, Method method, Behaviour behaviour, Operation operation, AchReturnCode code) {
        CATALOGUE.put(token, new Scenario(token, method, behaviour, operation, code));
    }

    /** The scenario of a token of the given method, if the token is in the catalogue. */
    static Optional<Scenario> of(String token, Method method) {
        return Optional.ofNullable(token == null ? null : CATALOGUE.get(token))
                .filter(s -> s.method == method);
    }

    /** The failure this scenario injects into a first call of {@code op}, or null. */
    Behaviour failureOn(Operation op) {
        return behaviour.failure && operation == op ? behaviour : null;
    }
}
