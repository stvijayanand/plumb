package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.RandomDistribution;
import net.jqwik.api.ShrinkingMode;
import net.jqwik.api.Tuple;
import net.jqwik.api.lifecycle.AfterContainer;
import net.jqwik.api.lifecycle.AfterProperty;
import net.jqwik.api.lifecycle.BeforeContainer;
import net.jqwik.api.lifecycle.BeforeProperty;
import net.jqwik.api.statistics.Statistics;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestContextManager;
import org.springframework.test.context.TestPropertySource;
import plumb.ledger.LedgerInvariants;
import plumb.ledger.LedgerProperties;
import plumb.outbox.OutboxEvent;
import tools.jackson.databind.JsonNode;

/**
 * Phase 2 gate evidence when the PSP misbehaves (#105): random sequences of payment API calls
 * across three merchants and both methods (card and ACH creates, refunds, voids, cancels, analysts'
 * review decisions, replays of earlier requests), clock advances and payers' step-up outcomes,
 * with the risk stub scripted per payment and both PSPs under chaos, the router spreading attempts
 * across them (#140). Once the sequence is over, the clock advances until every payment has
 * resolved, and then:
 *
 * <ul>
 *   <li>every PSP fact was applied at most once: no attempt ever moved back to a state it had left,
 *       or to the one it was in;
 *   <li>each attempt's state is the one the PSP it was pinned to holds, and the other PSP has no
 *       record of it (neither has, for an attempt that never made a PSP call); each refund's state
 *       is the one its capturing attempt's PSP holds; and the amounts captured and refunded are
 *       the PSPs';
 *   <li>each payment has exactly the ledger entries its state implies (its authorization, capture,
 *       void, expiry, payer ACH return and one refund for each refund the PSP said succeeded), none
 *       twice;
 *   <li>every request whose response was saved gets that response again when replayed, during the
 *       sequence and at the end;
 *   <li>the ledger's invariants (#80) hold.
 * </ul>
 *
 * <p><b>Routing.</b> Card's primary is PSP A and ACH's is PSP B, so both take attempts. Each PSP's
 * circuit opens after a few calls in a row with no answer that says what happened, which its chaos
 * makes common, and stays open only seconds: while one is open, new attempts fail over to the
 * other, and while both are, a create answers 503 {@code psp_unavailable} and its attempt ends
 * uncounted. Every later call on an attempt stays with its PSP, chaos and open circuit or not.
 *
 * <p><b>Chaos.</b> Each try sets a chaos profile of its own on each PSP (psp-simulator/README.md,
 * Chaos): timeouts after success and 5xx answers with and without effect on any call, and dropped,
 * duplicated and held (so out of order) webhooks, for the whole try: requests, clock advances and
 * step-up outcomes alike. Scenario tokens add webhooks duplicated and out of order for a payment's
 * whole life, declines, failed and returned debits and an ACH refund that fails after it succeeded.
 * A fact a request causes also comes back in its PSP call's answer, which a timeout or 5xx loses
 * but the sweeper's resend with the same key gets again. The facts a clock move emits (an ACH
 * debit's success, failure or return, an authorization's expiry, the PSP giving up on step-up, an
 * ACH refund's success or failure) and a step-up outcome's <i>authorized</i> come only by webhook:
 * one dropped is recovered by the sweeper's status query once the payment or refund has waited on
 * it too long (#119, design doc section 11, rows 30 and 32). A clock step waits only briefly for
 * the facts the PSP reports emitting, since some are dropped.
 *
 * <p><b>Statistics.</b> Each try collects the states every card and ACH payment went through
 * (from its {@code payment.updated} events: the transition tables are the payment record's, and
 * an attempt's own state, such as <i>failed</i> under a payment waiting to retry, doesn't count
 * toward them; attempts' states are collected too, to read, unchecked) and the chaos faults that
 * fired: a PSP call that timed
 * out (an unknown outcome after the PSP timeout), a webhook a PSP dropped or held, a webhook-only
 * fact whose webhook a PSP dropped, and a webhook the orchestrator received twice or after a later
 * fact of the same attempt. It also collects the PSP each attempt went to, and each attempt that
 * failed over: one routed to a PSP other than its method's primary. The run fails if any state of
 * either transition table, any of those faults, either PSP or a failover was never reached. Each
 * try ends its steps with one ACH debit that is returned, so <i>returned</i> doesn't rest on chance.
 *
 * <p>A broken apply-PSP-fact fails it: one that applies a duplicate fact again, instead of ignoring
 * it, moves an attempt back to a state it had left, even where the capture worker's resend then
 * brings the payment back to where the PSP holds it. (Checked by hand when the test was written
 * (#105): with {@code PspFacts} transitioning to the implied state instead of ignoring the fact, a
 * card ended <i>capturing</i> while PSP A held it <i>voided</i>.)
 *
 * <p>jqwik runs outside Spring's test support, so the class drives Spring's {@link
 * TestContextManager} itself. Its application context is its own, closed after the class, like
 * {@link SweeperTest}'s, and for the same reasons: a 2 s idempotency lock and a 1 s PSP timeout, so
 * the sweeper resolves an unknown outcome in seconds. Each try takes seconds of wall-clock time, so
 * a failing sequence is reported as it was generated, not shrunk.
 */
@DirtiesContext
@TestPropertySource(
        properties = {
            "plumb.orchestrator.idempotency.lock-duration=2s",
            "plumb.orchestrator.psp-timeout=1s",
            "plumb.orchestrator.sweeper.interval=100ms",
            // A step waits this long for the facts the PSPs emitted; some are dropped, and never come.
            "plumb.orchestrator.clock.fact-patience=200ms",
            // A risk decision that never comes is part of the plan: it must not open the breaker.
            "plumb.orchestrator.risk.circuit-breaker.failure-threshold=1000000",
            // Each method's primary is a different PSP, so both take attempts from the start.
            "plumb.orchestrator.routing.card=psp-a, psp-b",
            "plumb.orchestrator.routing.ach=psp-b, psp-a",
            // Chaos opens a circuit now and then, and it closes again soon: failover, and now and
            // then both open, within a try.
            "plumb.orchestrator.psps.psp-a.circuit-breaker.failure-threshold=2",
            "plumb.orchestrator.psps.psp-a.circuit-breaker.open-for=5s",
            "plumb.orchestrator.psps.psp-b.circuit-breaker.failure-threshold=2",
            "plumb.orchestrator.psps.psp-b.circuit-breaker.open-for=5s"
        })
class RandomApiSequencesTest extends OrchestratorTestBase {

    private static final TestContextManager SPRING = new TestContextManager(RandomApiSequencesTest.class);

    /** The states of design doc section 6's card table that a sequence can reach. */
    static final Set<String> CARD_STATES =
            Set.of(
                    "created",
                    "declined",
                    "authorizing",
                    "authorization_unknown",
                    "awaiting_step_up",
                    "authorized",
                    "in_review",
                    "capturing",
                    "capture_unknown",
                    "captured",
                    "voiding",
                    "void_unknown",
                    "voided",
                    "expired",
                    "failed",
                    "retry_scheduled");

    /** The states of design doc section 6's ACH table. */
    static final Set<String> ACH_STATES =
            Set.of(
                    "created",
                    "declined",
                    "in_review",
                    "submitting",
                    "submit_unknown",
                    "processing",
                    "succeeded",
                    "canceling",
                    "cancel_unknown",
                    "canceled",
                    "failed",
                    "retry_scheduled",
                    "returned");

    /** The simulators, by the name the orchestrator routes to. */
    static final Map<String, Simulators.Simulator> PSPS = Map.of("psp-a", Simulators.PSP_A, "psp-b", Simulators.PSP_B);

    static final Set<String> CHAOS_FAULTS =
            Set.of("timeout after success", "dropped", "duplicated", "held", "out of order", "webhook-only fact dropped");

    /**
     * The PSP facts that come only by webhook, never in a call's answer, which only the sweeper's
     * query can recover once dropped (#119). A step-up's <i>authorized</i> is one too, but looks
     * like an authorize's.
     */
    static final Set<String> WEBHOOK_ONLY_FACTS =
            Set.of("debit_succeeded", "debit_failed", "return", "expired", "authentication_failed",
                    "refund_succeeded", "refund_failed");

    /** Each in-flight state's unknown-outcome twin. */
    static final Map<String, String> UNKNOWN_TWINS =
            Map.of(
                    "authorizing", "authorization_unknown",
                    "capturing", "capture_unknown",
                    "voiding", "void_unknown",
                    "submitting", "submit_unknown",
                    "canceling", "cancel_unknown");

    /** A payment's states that wait on nothing: once every payment is in one, the sequence has resolved. */
    static final Set<String> RESOLVED =
            Set.of("captured", "voided", "expired", "declined", "failed", "canceled", "succeeded", "returned");

    /** A refund's states that wait on nothing. */
    static final Set<String> REFUND_RESOLVED = Set.of("succeeded", "failed");

    static final List<Tuple.Tuple2<Integer, String>> CARD_TOKENS =
            List.of(
                    Tuple.of(8, "card_ok"),
                    Tuple.of(2, "card_soft_decline"),
                    Tuple.of(1, "card_hard_decline"),
                    Tuple.of(2, "card_duplicate_webhooks"),
                    Tuple.of(2, "card_out_of_order_webhooks"));

    static final List<Tuple.Tuple2<Integer, String>> BANK_TOKENS =
            List.of(
                    Tuple.of(6, "bank_ok"),
                    Tuple.of(1, "bank_duplicate_webhooks"),
                    Tuple.of(1, "bank_out_of_order_webhooks"),
                    Tuple.of(5, "bank_debit_failed_r01"),
                    Tuple.of(1, "bank_debit_failed_r02"),
                    Tuple.of(1, "bank_returned_r01"),
                    Tuple.of(1, "bank_returned_r10"),
                    Tuple.of(1, "bank_refund_failed_after_success"));

    /** An empty decision: the risk service answers nothing, and the fallback policy applies. */
    static final List<Tuple.Tuple2<Integer, Optional<RiskDecision>>> RISK_DECISIONS =
            List.of(
                    Tuple.of(6, Optional.of(RiskDecision.APPROVE)),
                    Tuple.of(2, Optional.of(RiskDecision.STEP_UP)),
                    Tuple.of(4, Optional.of(RiskDecision.REVIEW)),
                    Tuple.of(1, Optional.of(RiskDecision.DECLINE)),
                    Tuple.of(1, Optional.empty()));

    /** How far a clock advance moves: past step-up give-up, ACH processing, retries, expiry. */
    static final List<Tuple.Tuple2<Integer, String>> ADVANCES =
            List.of(
                    Tuple.of(2, "PT5M"),
                    Tuple.of(2, "PT20M"),
                    Tuple.of(2, "PT6H"),
                    Tuple.of(4, "P1D"),
                    Tuple.of(2, "P2D"),
                    Tuple.of(1, "P3D"),
                    Tuple.of(2, "P8D"));

    @Autowired JdbcClient jdbc;
    @Autowired OrchestratorProperties properties;
    @Autowired LedgerProperties ledgerProperties;

    @BeforeContainer
    static void startTheClass() throws Exception {
        SPRING.beforeTestClass();
    }

    @BeforeProperty
    void injectSpring() throws Exception {
        SPRING.prepareTestInstance(this);
        receiveWebhooks();
    }

    @AfterProperty
    void calmThePsps() {
        clearChaos();
        clearPspFaults();
    }

    private static void clearChaos() {
        PSPS.values().forEach(psp -> psp.admin().clearChaos());
    }

    /** Closes the class's own application context ({@code @DirtiesContext}). */
    @AfterContainer
    static void finishTheClass() throws Exception {
        SPRING.afterTestClass();
    }

    @Property(tries = 20, shrinking = ShrinkingMode.OFF)
    void everyPaymentEndsAsThePspHoldsItWithItsLedgerEntriesOnce(
            @ForAll("chaosProfiles") ChaosProfile chaosOnA,
            @ForAll("chaosProfiles") ChaosProfile chaosOnB,
            @ForAll("sequences") List<Step> steps) {
        LedgerInvariants invariants = new LedgerInvariants(jdbc);
        LedgerInvariants.Snapshot before = invariants.snapshot();
        Sequence sequence = new Sequence(chaosOnA, chaosOnB);
        try {
            for (Step step : steps) {
                sequence.take(step);
            }
            sequence.createDebitToBeReturned();
            sequence.resolve();
        } finally {
            clearChaos();
        }

        sequence.assertEveryPaymentIsAsThePspHoldsIt();
        sequence.assertEveryAttemptOnlyMovesOn();
        sequence.assertEachPaymentHasTheLedgerEntriesItsStateImplies();
        sequence.assertEverySavedResponseReplays();
        invariants.assertAlwaysHold(before);
        sequence.collectStatistics();
        checkCoverage();
    }

    /**
     * Fails the run unless every state of both tables, every chaos fault, both PSPs and a failover
     * were reached.
     */
    private static void checkCoverage() {
        Statistics.label("psps").coverage(coverage -> PSPS.keySet().forEach(p -> coverage.check(p).count(c -> c > 0)));
        Statistics.label("cases").coverage(coverage -> coverage.check("failed over").count(c -> c > 0));
        Statistics.label("card states")
                .coverage(coverage -> CARD_STATES.forEach(s -> coverage.check(s).count(c -> c > 0)));
        Statistics.label("ach states")
                .coverage(coverage -> ACH_STATES.forEach(s -> coverage.check(s).count(c -> c > 0)));
        Statistics.label("chaos faults")
                .coverage(coverage -> CHAOS_FAULTS.forEach(f -> coverage.check(f).count(c -> c > 0)));
    }

    @Provide
    Arbitrary<List<Step>> sequences() {
        Arbitrary<Kind> kinds =
                Arbitraries.frequency(
                        List.of(
                                Tuple.of(6, Kind.CREATE_CARD),
                                Tuple.of(5, Kind.CREATE_ACH),
                                Tuple.of(3, Kind.REFUND),
                                Tuple.of(5, Kind.VOID),
                                Tuple.of(5, Kind.CANCEL),
                                Tuple.of(2, Kind.REVIEW),
                                Tuple.of(2, Kind.STEP_UP),
                                Tuple.of(3, Kind.REPLAY),
                                Tuple.of(3, Kind.ADVANCE_CLOCK)));
        // Uniform, with no edge cases: a choice picks by its remainder, so jqwik's bias toward
        // small numbers would favour the first option of every list.
        Arbitrary<Integer> choices =
                Arbitraries.integers()
                        .between(0, 1_000_000)
                        .withDistribution(RandomDistribution.uniform())
                        .withoutEdgeCases();
        return Combinators.combine(kinds, choices, choices, choices, choices)
                .as(Step::new)
                .list()
                .ofMinSize(15)
                .ofMaxSize(35);
    }

    @Provide
    Arbitrary<ChaosProfile> chaosProfiles() {
        return Combinators.combine(
                        Arbitraries.longs().between(1, Long.MAX_VALUE),
                        Arbitraries.of(0.25, 0.35),
                        Arbitraries.of(0.05, 0.1),
                        Arbitraries.of(0.05, 0.1),
                        Arbitraries.of(0.0, 0.2, 0.4),
                        Arbitraries.of(0.0, 0.2),
                        Arbitraries.of(0.1, 0.3))
                .as(ChaosProfile::new);
    }

    enum Kind {
        CREATE_CARD,
        CREATE_ACH,
        REFUND,
        VOID,
        CANCEL,
        REVIEW,
        STEP_UP,
        REPLAY,
        ADVANCE_CLOCK
    }

    /**
     * What happens next, and four free choices the sequence reads it with: which merchant or
     * payment, which token, risk decision or amount. A step that finds nothing to act on (a void
     * with no card to void) is skipped.
     */
    record Step(Kind kind, int a, int b, int c, int d) {}

    /** A try's chaos on one PSP: call faults and webhook faults, all along (see the class comment). */
    record ChaosProfile(
            long seed,
            double timeoutAfterSuccessRate,
            double errorWithEffectRate,
            double errorWithoutEffectRate,
            double dropWebhookRate,
            double duplicateWebhookRate,
            double outOfOrderWebhookRate) {

        String json() {
            return """
                    {"seed":%d,"timeoutAfterSuccessRate":%s,"errorWithEffectRate":%s,\
                    "errorWithoutEffectRate":%s,"dropWebhookRate":%s,"duplicateWebhookRate":%s,\
                    "outOfOrderWebhookRate":%s}"""
                    .formatted(
                            seed,
                            timeoutAfterSuccessRate,
                            errorWithEffectRate,
                            errorWithoutEffectRate,
                            dropWebhookRate,
                            duplicateWebhookRate,
                            outOfOrderWebhookRate);
        }
    }

    /**
     * What happens to a payment still open when the sequence is over: an analyst approves or
     * declines it if it is in review; the merchant voids a card in review, or cancels an ACH debit
     * processing or any payment waiting to retry; or it is left, so a card in review expires.
     */
    enum FollowUp {
        APPROVE,
        DECLINE,
        VOID_OR_CANCEL,
        LEAVE
    }

    /** A request a merchant or analyst sent, and what it got back. */
    record Sent(String path, Map<String, String> headers, String body, Http.Response response) {}

    /** A payment the sequence created, as far as choosing the next step needs. */
    static final class Payment {
        final String id;
        final Merchant merchant;
        final String method;
        /** What the merchant or analyst does about it once the sequence is over, if it still can. */
        final FollowUp followUp;
        final List<String> refundIds = new ArrayList<>();

        Payment(String id, Merchant merchant, String method, FollowUp followUp) {
            this.id = id;
            this.merchant = merchant;
            this.method = method;
            this.followUp = followUp;
        }
    }

    /** One try: its merchants, the payments and requests it made, and its chaos. */
    private final class Sequence {

        final List<Merchant> merchants = new ArrayList<>();
        final List<Payment> payments = new ArrayList<>();
        final List<Sent> sent = new ArrayList<>();
        /** The first risk decision of each payment, by merchant and amount, which are unique in a try. */
        final Map<String, Optional<RiskDecision>> planned = new ConcurrentHashMap<>();
        /** The payments the risk stub has been asked about: later attempts are approved. */
        final Set<UUID> scored = ConcurrentHashMap.newKeySet();
        /** Every webhook delivery state a PSP was seen to give the try's facts. */
        final Set<String> deliveryStates = new HashSet<>();
        /** How many payments the try has asked to create: it makes each amount unique. */
        int creates;

        Sequence(ChaosProfile chaosOnA, ChaosProfile chaosOnB) {
            for (String tier : List.of("new", "established", "new")) {
                Merchant merchant = newMerchant(tier);
                risk.script(merchant.id(), this::decide);
                merchants.add(merchant);
            }
            Simulators.PSP_A.admin().chaos(chaosOnA.json());
            Simulators.PSP_B.admin().chaos(chaosOnB.json());
        }

        Optional<RiskDecision> decide(RiskClient.RiskRequest request) {
            if (!scored.add(request.paymentId())) {
                return Optional.of(RiskDecision.APPROVE);
            }
            return planned.getOrDefault(
                    request.merchantId() + ":" + request.amount(), Optional.of(RiskDecision.APPROVE));
        }

        void take(Step step) {
            switch (step.kind()) {
                case CREATE_CARD -> create(step, "card", pickWeighted(CARD_TOKENS, step.b()), 1 + step.d() % 3_000);
                case CREATE_ACH ->
                        create(
                                step,
                                "ach",
                                pickWeighted(BANK_TOKENS, step.b()),
                                // Over the fallback policy's $5,000 cap a third of the time.
                                step.d() % 3 == 0 ? 5_001 + step.d() % 2_000 : 1 + step.d() % 5_000);
                case REFUND -> refund(step);
                case VOID -> command(step, "void", p -> p.method.equals("card") && inState(p, "authorized", "in_review"));
                case CANCEL ->
                        command(
                                step,
                                "cancel",
                                p -> (p.method.equals("ach") && inState(p, "processing")) || inState(p, "retry_scheduled"));
                case REVIEW -> review(step);
                case STEP_UP -> stepUp(step);
                case REPLAY -> replay(step);
                case ADVANCE_CLOCK -> advance(pickWeighted(ADVANCES, step.a()));
            }
        }

        /**
         * Creates a payment. One in ten is a void or cancel whose request the PSP loses: a card held
         * for review and voided at once, or an ACH debit canceled at once, under a token that makes
         * that call's first try a 500 with no effect, so the payment waits in <i>void unknown</i> or
         * <i>cancel unknown</i> for the sweeper. (Under a timeout after success, the fact's webhook
         * usually arrives before the timeout, so those states would be rare.) Another one card in
         * ten is held for review and left there to expire.
         */
        private void create(Step step, String method, String token, int dollars) {
            int scenario = step.d() / 31 % 10;
            boolean lostCommand = scenario == 0;
            boolean leftToExpire = scenario == 1 && method.equals("card");
            if (lostCommand) {
                token = method.equals("card") ? "card_5xx_without_effect_on_void" : "bank_5xx_without_effect_on_cancel";
            } else if (leftToExpire) {
                token = "card_ok";
            }
            Optional<RiskDecision> decision =
                    lostCommand && method.equals("card") || leftToExpire
                            ? Optional.of(RiskDecision.REVIEW)
                            : lostCommand ? Optional.of(RiskDecision.APPROVE) : pickWeighted(RISK_DECISIONS, step.c());
            FollowUp followUp = leftToExpire ? FollowUp.LEAVE : FollowUp.values()[step.d() / 7 % FollowUp.values().length];
            Payment payment =
                    requestPayment(pick(merchants, step.a()), method, token, dollars, decision, followUp).orElse(null);
            if (payment == null) {
                return;
            }
            if (lostCommand) {
                Statistics.label("cases").collect(method + (method.equals("card") ? " void lost" : " cancel lost"));
                sendCommand(payment, method.equals("card") ? "void" : "cancel");
            } else if (leftToExpire) {
                Statistics.label("cases").collect("card left in review");
            }
        }

        /**
         * An ACH debit the payer's bank returns, approved and left alone. Made once the random
         * steps are over, so no cancel of theirs can reach it: a random one often is canceled while
         * <i>processing</i>, and a run could then end with none <i>returned</i> (#160).
         */
        void createDebitToBeReturned() {
            requestPayment(merchants.getFirst(), "ach", "bank_returned_r01", 100, Optional.of(RiskDecision.APPROVE), FollowUp.LEAVE);
        }

        /** Asks for a payment with the risk decision it is to get; empty if none was made. */
        private Optional<Payment> requestPayment(
                Merchant merchant,
                String method,
                String token,
                int dollars,
                Optional<RiskDecision> decision,
                FollowUp followUp) {
            // Unique in the try, so the risk stub can tell the payment by it.
            long amount = dollars * 100L + ++creates % 100;
            planned.put(merchant.id() + ":" + amount, decision);
            String body =
                    """
                    {"amount":%d,"method":"%s","pspToken":"%s","invoiceReference":"inv-%s"}"""
                            .formatted(amount, method, token, UUID.randomUUID());
            Http.Response response = send("/payments", merchant.auth(UUID.randomUUID().toString()), body);
            Optional<Payment> payment =
                    text(response.body().path("id"))
                            .or(() -> text(response.body().path("paymentId")))
                            .map(id -> new Payment(id, merchant, method, followUp));
            payment.ifPresent(payments::add);
            return payment;
        }

        private void refund(Step step) {
            List<Payment> refundable = candidates(p -> inState(p, "captured", "succeeded"));
            if (refundable.isEmpty()) {
                return;
            }
            Payment payment = pick(refundable, step.a());
            JsonNode current = getPayment(payment.merchant, payment.id).body();
            long left = current.path("amounts").path("captured").asLong() - current.path("amounts").path("refunded").asLong();
            if (left <= 0) {
                return;
            }
            // ACH refunds are full only: a partial one is refused, and that is saved too.
            long amount = step.b() % 3 == 0 ? 1 + step.c() % left : left;
            Http.Response response =
                    send(
                            "/payments/" + payment.id + "/refunds",
                            payment.merchant.auth(UUID.randomUUID().toString()),
                            "{\"amount\":%d}".formatted(amount));
            String refundId = text(response.body().path("id")).orElse(null);
            if (refundId != null && !payment.refundIds.contains(refundId)) {
                payment.refundIds.add(refundId);
            }
        }

        /** A void or cancel of a payment it fits, or now and then of any payment: refused, and saved. */
        private void command(Step step, String command, Predicate<Payment> fits) {
            List<Payment> targets = step.d() % 6 == 0 ? payments : candidates(fits);
            if (targets.isEmpty()) {
                return;
            }
            Payment payment = pick(targets, step.a());
            sendCommand(payment, command);
        }

        private void review(Step step) {
            List<Payment> inReview = candidates(p -> inState(p, "in_review"));
            if (inReview.isEmpty()) {
                return;
            }
            decideReview(pick(inReview, step.a()), step.b() % 2 == 0 ? "approve" : "decline");
        }

        private void decideReview(Payment payment, String decision) {
            send(
                    "/admin/payments/" + payment.id + "/review-decision",
                    Map.of("Idempotency-Key", UUID.randomUUID().toString()),
                    "{\"decision\":\"%s\"}".formatted(decision));
        }

        private void stepUp(Step step) {
            List<JsonNode> waiting = new ArrayList<>();
            for (Payment payment : payments) {
                JsonNode attempts = getPayment(payment.merchant, payment.id).at("attempts");
                JsonNode last = attempts.get(attempts.size() - 1);
                if (last != null && last.path("state").asString().equals("awaiting_step_up")) {
                    waiting.add(last);
                }
            }
            if (waiting.isEmpty()) {
                return;
            }
            JsonNode attempt = pick(waiting, step.a());
            pinnedTo(attempt)
                    .orElseThrow()
                    .admin()
                    .stepUp(attempt.path("id").asString(), step.b() % 3 == 0 ? "failed" : "passed");
        }

        private void replay(Step step) {
            if (sent.isEmpty()) {
                return;
            }
            int index = step.a() % sent.size();
            Sent original = sent.get(index);
            Http.Response again = http().post(original.path(), original.headers(), original.body());
            if (saved(original.response())) {
                assertReplayed(original, again);
            } else {
                // Nothing was saved, so the request ran again: what it got now is what it got.
                sent.set(index, new Sent(original.path(), original.headers(), original.body(), again));
                Statistics.label("replays").collect("not saved: ran again");
            }
        }

        private void followUp(Payment payment) {
            String state = getPayment(payment.merchant, payment.id).string("state");
            switch (payment.followUp) {
                case APPROVE, DECLINE -> {
                    if (state.equals("in_review")) {
                        decideReview(payment, payment.followUp == FollowUp.APPROVE ? "approve" : "decline");
                    }
                }
                case VOID_OR_CANCEL -> {
                    if (state.equals("in_review") && payment.method.equals("card")) {
                        sendCommand(payment, "void");
                    } else if (state.equals("processing") || state.equals("retry_scheduled")) {
                        sendCommand(payment, "cancel");
                    }
                }
                case LEAVE -> {
                    // A card in review expires; anything else resolves on its own.
                }
            }
        }

        private void advance(String by) {
            // The clock move releases every fact the PSPs hold back: note them first.
            noteHeldWebhooks();
            Http.Response advanced = advanceClock(by);
            assertThat(advanced.status()).as(advanced.text()).isEqualTo(200);
        }

        /**
         * Advances the clock until every payment has resolved. First each payment's follow-up, then
         * past every card authorization's expiry, so a card left in review expires; then three days
         * at a time, approving or declining each payment still in review, until every payment and
         * refund has looked resolved and unchanged for {@link #quietWindow()}.
         */
        void resolve() {
            for (Payment payment : payments) {
                followUp(payment);
            }
            advance("P8D");
            long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
            String lookEvery = "P3D";
            Duration quietWindow = quietWindow();
            Duration unchangedFor = Duration.ZERO;
            Map<String, String> previous = Map.of();
            while (true) {
                for (Payment payment : candidates(p -> inState(p, "in_review"))) {
                    decideReview(payment, payment.followUp == FollowUp.DECLINE ? "decline" : "approve");
                }
                awaitNoPspCallOutstanding();
                Map<String, String> now = look();
                if (now.equals(previous) && now.values().stream().allMatch(RandomApiSequencesTest::resolved)) {
                    unchangedFor = unchangedFor.plus(Duration.parse(lookEvery));
                    if (unchangedFor.compareTo(quietWindow) >= 0) {
                        return;
                    }
                } else {
                    unchangedFor = Duration.ZERO;
                }
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("payments still in flight:\n" + describeUnresolved(now));
                }
                previous = now;
                advance(lookEvery);
            }
        }

        /**
         * The longest a resolved payment or refund can wait for a fact that only comes by webhook,
         * if that webhook is dropped (#132): an ACH debit or refund <i>succeeded</i> learns of a
         * return or failure only from its status query. The first comes the ACH wait in business
         * days after it succeeded, a weekend for each five or part of five, and finds the fact if
         * the PSP's return days are fewer; a recheck later covers one more.
         */
        private Duration quietWindow() {
            OrchestratorProperties.WebhookWaits waits = properties.sweeper().webhookWaits();
            int businessDays = waits.achBusinessDays();
            int weekendDays = 2 * ((businessDays + 4) / 5);
            return Duration.ofDays(businessDays + weekendDays).plus(waits.recheck());
        }

        private String describeUnresolved(Map<String, String> looks) {
            StringBuilder unresolved = new StringBuilder();
            for (Payment payment : payments) {
                if (!resolved(looks.get(payment.id))) {
                    unresolved.append(describe(payment)).append('\n');
                }
            }
            return unresolved.toString();
        }

        /**
         * Everything about a payment a failure needs: its state and attempts here, and for each
         * attempt each PSP's record, the facts its PSP emitted with their delivery, what the inbox
         * did with each and the PSP calls the orchestrator made, with their answers.
         */
        String describe(Payment payment) {
            StringBuilder about = new StringBuilder();
            Http.Response current = getPayment(payment.merchant, payment.id);
            about.append("payment ").append(payment.id).append(' ').append(current.text()).append('\n');
            for (JsonNode attempt : current.at("attempts")) {
                String attemptId = attempt.path("id").asString();
                PSPS.forEach((name, psp) ->
                        about.append("  ").append(name).append(": ").append(pspPayment(psp, attemptId).text()).append('\n'));
                pinnedTo(attempt).ifPresent(psp -> {
                    Map<String, String> deliveries = psp.admin().deliveries(attemptId);
                    for (JsonNode fact : psp.admin().facts(attemptId)) {
                        String eventId = fact.path("eventId").asString();
                        about.append("  fact ").append(eventId).append(' ').append(fact.path("type").asString())
                                .append(" at ").append(fact.path("occurredAt").asString())
                                .append(", ").append(deliveries.get(eventId)).append('\n');
                    }
                });
                inbox(attemptId).forEach(f -> about.append("  inbox ").append(f).append('\n'));
                pspCalls.answers(attemptId)
                        .forEach(a -> about.append("  call ").append(a.call().operation()).append(" -> ")
                                .append(a.result()).append(" in ").append(a.took().toMillis()).append(" ms\n"));
            }
            for (String refundId : payment.refundIds) {
                about.append("  refund ").append(getRefund(payment.merchant, payment.id, refundId).text());
                PSPS.forEach((name, psp) ->
                        about.append(' ').append(name).append(": ").append(pspRefund(psp, refundId).text()));
                about.append('\n');
            }
            paymentEvents(payment.id).stream()
                    .filter(e -> e.type().equals("break.raised"))
                    .forEach(e -> about.append("  break ").append(e.payload()).append('\n'));
            return about.toString();
        }

        /** Waits, for up to 15 s, until no PSP call is in flight or of unknown outcome: the sweeper's work. */
        private void awaitNoPspCallOutstanding() {
            long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while (anyPspCallOutstanding() && System.nanoTime() < deadline) {
                sleep(200);
            }
        }

        private boolean anyPspCallOutstanding() {
            return look().values().stream().anyMatch(RandomApiSequencesTest::pspCallOutstanding);
        }

        /** Every payment's state, and every attempt's and refund's, by payment. */
        private Map<String, String> look() {
            Map<String, String> states = new LinkedHashMap<>();
            for (Payment payment : payments) {
                JsonNode current = getPayment(payment.merchant, payment.id).body();
                StringBuilder state = new StringBuilder(current.path("state").asString());
                current.path("attempts").forEach(a -> state.append(" attempt:").append(a.path("state").asString()));
                for (String refundId : payment.refundIds) {
                    String refund = getRefund(payment.merchant, payment.id, refundId).string("state");
                    state.append(" refund:").append(refund.equals("requested") && accepted(refundId) ? "accepted" : refund);
                }
                states.put(payment.id, state.toString());
            }
            return states;
        }

        /** Whether the PSP has answered the refund, which the API's refund doesn't say. */
        private boolean accepted(String refundId) {
            return jdbc.sql("SELECT psp_reference IS NOT NULL FROM refund WHERE id = ?")
                    .param(UUID.fromString(refundId))
                    .query(Boolean.class)
                    .single();
        }

        // ---- What must hold. ----

        /**
         * Each attempt is in the state the PSP it was pinned to holds it in, and the other PSP has
         * no record of it; neither has if no call reached a PSP (a risk decline, an attempt closed
         * uncounted). Each refund is in the state its capturing attempt's PSP holds it in, and the
         * other PSP has no record of it. The payment's amounts captured and refunded are the PSPs'.
         */
        void assertEveryPaymentIsAsThePspHoldsIt() {
            for (Payment payment : payments) {
                JsonNode current = getPayment(payment.merchant, payment.id).body();
                long captured = 0;
                long refunded = 0;
                Optional<Simulators.Simulator> capturedAt = Optional.empty();
                for (JsonNode attempt : current.path("attempts")) {
                    String attemptId = attempt.path("id").asString();
                    String state = attempt.path("state").asString();
                    String as = "payment %s attempt %s, %s here, pinned to %s".formatted(payment.id, attemptId, state, attempt.path("psp"));
                    if (!reachedThePsp(payment, attemptId)) {
                        PSPS.values().forEach(psp -> assertThat(pspPayment(psp, attemptId).status()).as(as).isEqualTo(404));
                        continue;
                    }
                    Simulators.Simulator pinned = pinnedTo(attempt).orElseThrow(() -> new AssertionError("no PSP: " + as));
                    assertNoOtherPspHasIt(pinned, "/v1/payments/" + attemptId, as);
                    Http.Response held = pspPayment(pinned, attemptId);
                    String asHeld = as + ": " + held.text();
                    assertThat(held.status()).as(asHeld).isEqualTo(200);
                    String pspState = held.string("payment", "state");
                    if (payment.method.equals("card") && state.equals("failed")) {
                        // Declined by the PSP, or the payer failed step-up.
                        assertThat(pspState).as(asHeld).isIn("declined", "failed");
                    } else {
                        assertThat(pspState).as(asHeld).isEqualTo(state);
                    }
                    long pspCaptured =
                            payment.method.equals("card")
                                    ? held.number("payment", "capturedAmount")
                                    : Set.of("succeeded", "returned").contains(pspState) ? held.number("payment", "amount") : 0;
                    assertThat(attempt.path("amounts").path("captured").asLong()).as(asHeld).isEqualTo(pspCaptured);
                    captured += pspCaptured;
                    refunded += held.number("payment", "refundedAmount");
                    if (pspCaptured > 0) {
                        capturedAt = Optional.of(pinned);
                    }
                }
                assertThat(current.path("amounts").path("captured").asLong()).as("payment %s captured", payment.id).isEqualTo(captured);
                assertThat(current.path("amounts").path("refunded").asLong()).as("payment %s refunded", payment.id).isEqualTo(refunded);
                for (String refundId : payment.refundIds) {
                    Simulators.Simulator refundedAt =
                            capturedAt.orElseThrow(() -> new AssertionError("refund " + refundId + " of an uncaptured payment " + payment.id));
                    Http.Response held = pspRefund(refundedAt, refundId);
                    assertThat(getRefund(payment.merchant, payment.id, refundId).string("state"))
                            .as("refund %s at %s: %s", refundId, refundedAt.name(), held.text())
                            .isEqualTo(held.string("refund", "state"));
                    assertNoOtherPspHasIt(refundedAt, "/v1/refunds/" + refundId, "refund " + refundId);
                }
            }
        }

        /**
         * Every PSP fact was applied at most once: each attempt's {@code attempt.updated} events
         * only move it on, never to the state it was in, and never back to a state it had left,
         * but for the loops the transition tables have: an in-flight state again from its
         * unknown-outcome twin (no record, or a resend), and <i>processing</i> and <i>canceling</i>
         * again around a cancel that came too late. A duplicate or out-of-order fact applied again
         * shows here even when the payment ends where it should.
         */
        void assertEveryAttemptOnlyMovesOn() {
            for (Payment payment : payments) {
                Map<String, List<String>> paths = new LinkedHashMap<>();
                for (OutboxEvent event : paymentEvents(payment.id)) {
                    if (event.type().equals("attempt.updated")) {
                        paths.computeIfAbsent(event.payload().path("attempt_id").asString(), a -> new ArrayList<>())
                                .add(event.payload().path("state").asString());
                    }
                }
                paths.forEach(
                        (attemptId, path) -> {
                            for (int i = 1; i < path.size(); i++) {
                                String from = path.get(i - 1);
                                String to = path.get(i);
                                boolean loop =
                                        from.equals(UNKNOWN_TWINS.get(to))
                                                || to.equals("processing") && from.startsWith("cancel")
                                                || to.equals("canceling") && from.equals("processing");
                                assertThat(!to.equals(from) && (loop || !path.subList(0, i).contains(to)))
                                        .as("attempt %s of %s moved %s -> %s; its path: %s\n%s",
                                                attemptId, payment.id, from, to, path, describe(payment))
                                        .isTrue();
                            }
                        });
            }
        }

        /**
         * Whether the attempt ever made a PSP call: not one that a risk decline or an uncounted
         * close ended first, nor an ACH payment an analyst declined before it was submitted.
         */
        private boolean reachedThePsp(Payment payment, String attemptId) {
            return paymentEvents(payment.id).stream()
                    .filter(e -> e.type().equals("attempt.updated"))
                    .map(OutboxEvent::payload)
                    .filter(p -> p.path("attempt_id").asString().equals(attemptId))
                    .anyMatch(p -> Set.of("authorizing", "submitting").contains(p.path("state").asString()));
        }

        /**
         * Each merchant's ledger entries, by business key, are exactly those its payments' states
         * imply, each once: a card's authorization, closed once, by its capture, its void or the
         * ledger's expiry job; a card's capture; an ACH debit's capture and its payer ACH return;
         * and a refund for each refund the PSP said succeeded, even one that failed after.
         *
         * <p>A capture or void applied only after the clock passed the authorization's expiry and
         * grace period (its outcome was unknown, and the sweeper resolved it after an advance) may
         * find the pending entry already closed by the expiry job: the capture posts as a late
         * capture, closing nothing, and the void posts nothing. One applied before can't.
         */
        void assertEachPaymentHasTheLedgerEntriesItsStateImplies() {
            for (Merchant merchant : merchants) {
                Map<String, JsonNode> posted = new LinkedHashMap<>();
                List<String> keys = new ArrayList<>();
                for (OutboxEvent event : ledgerEvents(merchant.id())) {
                    keys.add(event.payload().path("business_key").asString());
                    posted.put(event.payload().path("business_key").asString(), event.payload());
                }
                List<String> expected = new ArrayList<>();
                for (Payment payment : payments) {
                    if (payment.merchant.equals(merchant)) {
                        expected.addAll(expectedEntries(payment, posted, keys));
                    }
                }
                assertThat(keys).as("merchant %s's ledger entries", merchant.id()).doesNotHaveDuplicates();
                assertThat(keys).as("merchant %s's ledger entries", merchant.id()).containsExactlyInAnyOrderElementsOf(expected);
            }
        }

        /**
         * The entries the payment's state implies. Whether a card's capture or void came too late to
         * close its authorization's pending entry is decided from two clocks, not from what was
         * posted: when its PSP authorized it, plus the authorization expiry and the ledger's grace
         * period, against when the attempt reached its state. The clock only moves on, so one that
         * got there before that deadline closed the pending entry, with no expiry; only one that got
         * there after it may find the expiry job was first, and then the expiry entry comes first.
         */
        private List<String> expectedEntries(Payment payment, Map<String, JsonNode> posted, List<String> order) {
            JsonNode current = getPayment(payment.merchant, payment.id).body();
            String state = current.path("state").asString();
            String key = "payment:" + payment.id + ":";
            List<String> entries =
                    new ArrayList<>(
                            switch (state) {
                                case "captured", "voided" -> closedAuthorization(payment, current, key, posted, order);
                                case "expired" -> List.of(key + "authorization", key + "expiry");
                                case "succeeded" -> List.of(key + "capture");
                                case "returned" -> List.of(key + "capture", key + "ach-return");
                                default -> List.<String>of();
                            });
            Set<String> succeeded = new HashSet<>();
            for (JsonNode attempt : current.path("attempts")) {
                pinnedTo(attempt).ifPresent(psp -> {
                    for (JsonNode fact : psp.admin().facts(attempt.path("id").asString())) {
                        if (fact.path("type").asString().equals("refund_succeeded")) {
                            succeeded.add(fact.path("refundId").asString());
                        }
                    }
                });
            }
            succeeded.forEach(refundId -> entries.add("refund:" + refundId));
            return entries;
        }

        /** A captured or voided card's entries: its authorization, closed by its capture or void in time, or by the expiry job. */
        private List<String> closedAuthorization(
                Payment payment, JsonNode current, String key, Map<String, JsonNode> posted, List<String> order) {
            String state = current.path("state").asString();
            String closer = key + (state.equals("captured") ? "capture" : "void");
            JsonNode attempt = null;
            for (JsonNode candidate : current.path("attempts")) {
                if (candidate.path("state").asString().equals(state)) {
                    attempt = candidate;
                }
            }
            assertThat(attempt).as("payment %s's %s attempt", payment.id, state).isNotNull();
            String attemptId = attempt.path("id").asString();
            Simulators.Simulator psp = pinnedTo(attempt).orElseThrow();
            Instant authorizedAt =
                    psp.admin().facts(attemptId).stream()
                            .filter(f -> f.path("type").asString().equals("authorized"))
                            .map(f -> Instant.parse(f.path("occurredAt").asString()))
                            .findFirst()
                            .orElseThrow(() -> new AssertionError(psp.name() + " never authorized attempt " + attemptId));
            Instant deadline =
                    authorizedAt
                            .plus(properties.psp(attempt.path("psp").asString()).authorizationExpiry())
                            .plus(ledgerProperties.authorizationGracePeriod());
            Instant reached =
                    paymentEvents(payment.id).stream()
                            .filter(e -> e.type().equals("attempt.updated"))
                            .filter(e -> e.payload().path("attempt_id").asString().equals(attemptId))
                            .filter(e -> e.payload().path("state").asString().equals(state))
                            .map(OutboxEvent::occurredAt)
                            .findFirst()
                            .orElseThrow(() -> new AssertionError("no event for attempt " + attemptId + " reaching " + state));
            boolean late = !reached.isBefore(deadline) && posted.containsKey(key + "expiry");
            if (!late) {
                // In time, so the capture or void closed the pending entry itself.
                if (state.equals("captured")) {
                    assertThat(posted.get(closer)).as("payment %s's capture", payment.id).isNotNull();
                    assertThat(posted.get(closer).path("closed_pending_entry").isNull())
                            .as("payment %s's capture, at %s before its authorization lapsed at %s, closes it", payment.id, reached, deadline)
                            .isFalse();
                }
                return List.of(key + "authorization", closer);
            }
            Statistics.label("cases").collect(state.equals("captured") ? "late capture" : "late void");
            assertThat(order.indexOf(key + "expiry"))
                    .as("payment %s's expiry comes before its late %s", payment.id, state)
                    .isLessThan(state.equals("captured") ? order.indexOf(closer) : Integer.MAX_VALUE);
            if (state.equals("captured")) {
                assertThat(posted.get(closer).path("closed_pending_entry").isNull())
                        .as("payment %s's late capture closes nothing", payment.id)
                        .isTrue();
                return List.of(key + "authorization", key + "expiry", closer);
            }
            // A late void closes nothing, so posts nothing.
            return List.of(key + "authorization", key + "expiry");
        }

        /** Every request whose response was saved gets it again: the same status and body. */
        void assertEverySavedResponseReplays() {
            for (Sent original : sent) {
                if (saved(original.response())) {
                    assertReplayed(original, http().post(original.path(), original.headers(), original.body()));
                }
            }
        }

        private void assertReplayed(Sent original, Http.Response again) {
            assertThat(again.status()).as("replaying %s %s: %s", original.path(), original.body(), again.text()).isEqualTo(original.response().status());
            assertThat(again.text()).as("replaying %s %s", original.path(), original.body()).isEqualTo(original.response().text());
            Statistics.label("replays").collect("saved response " + original.response().status());
        }

        // ---- Statistics. ----

        /**
         * The states reached, the PSP each attempt went to, each attempt that failed over, and the
         * chaos faults that fired (see the class comment).
         */
        void collectStatistics() {
            for (Payment payment : payments) {
                Set<String> reached = new LinkedHashSet<>();
                Set<String> attemptsReached = new LinkedHashSet<>();
                for (OutboxEvent event : paymentEvents(payment.id)) {
                    String state = event.payload().path("state").asString();
                    switch (event.type()) {
                        case "payment.updated" -> reached.add(state);
                        case "attempt.updated" -> attemptsReached.add(state);
                        default -> {}
                    }
                }
                reached.forEach(state -> Statistics.label(payment.method + " states").collect(state));
                attemptsReached.forEach(state -> Statistics.label(payment.method + " attempt states").collect(state));
                // Both PSPs support both methods here, so an attempt off its method's primary
                // failed over: the primary's circuit was open when it was routed.
                String primary = properties.routing(Method.fromWireName(payment.method).orElseThrow()).getFirst();
                for (JsonNode attempt : getPayment(payment.merchant, payment.id).at("attempts")) {
                    pinnedTo(attempt).ifPresent(psp -> {
                        Statistics.label("psps").collect(psp.name());
                        if (!psp.name().equals(primary)) {
                            Statistics.label("cases").collect("failed over");
                        }
                        collectChaos(psp, attempt.path("id").asString());
                    });
                    if (attempt.path("uncountedReason").asString("").equals("PSP_UNAVAILABLE")) {
                        Statistics.label("cases").collect("both PSPs unavailable");
                    }
                }
            }
            noteHeldWebhooks();
            deliveryStates.stream()
                    .filter(s -> s.equals("dropped") || s.equals("held"))
                    .forEach(s -> Statistics.label("chaos faults").collect(s));
        }

        private void collectChaos(Simulators.Simulator psp, String attemptId) {
            Map<String, String> deliveries = psp.admin().deliveries(attemptId);
            for (JsonNode fact : psp.admin().facts(attemptId)) {
                if (WEBHOOK_ONLY_FACTS.contains(fact.path("type").asString())
                        && "dropped".equals(deliveries.get(fact.path("eventId").asString()))) {
                    Statistics.label("chaos faults").collect("webhook-only fact dropped");
                    Statistics.label("webhook-only facts dropped").collect(fact.path("type").asString());
                }
            }
            for (PspCallLog.Answered answered : pspCalls.answers(attemptId)) {
                if (answered.result() instanceof PspResult.Unknown
                        && answered.took().compareTo(Duration.ofMillis(900)) >= 0) {
                    Statistics.label("chaos faults").collect("timeout after success");
                }
            }
            Set<String> seen = new HashSet<>();
            long latest = -1;
            for (OrchestratorRelay.Delivery delivery : OrchestratorRelay.INSTANCE.deliveries(attemptId)) {
                if (!seen.add(delivery.eventId())) {
                    Statistics.label("chaos faults").collect("duplicated");
                }
                long number = Long.parseLong(delivery.eventId().replaceAll("\\D", ""));
                if (number < latest) {
                    Statistics.label("chaos faults").collect("out of order");
                }
                latest = Math.max(latest, number);
            }
        }

        // ---- Helpers. ----

        /** Notes the try's facts the PSPs hold back now: held ones are released by the next fact or clock move. */
        private void noteHeldWebhooks() {
            Set<String> attemptIds = attemptIds();
            PSPS.values().forEach(psp -> deliveryStates.addAll(psp.admin().deliveryStates(attemptIds)));
        }

        /** Every attempt of the try's payments. */
        private Set<String> attemptIds() {
            Set<String> attemptIds = new HashSet<>();
            for (Payment payment : payments) {
                getPayment(payment.merchant, payment.id).at("attempts").forEach(a -> attemptIds.add(a.path("id").asString()));
            }
            return attemptIds;
        }

        /** A merchant's void or cancel of the payment, under a new key. */
        private void sendCommand(Payment payment, String command) {
            send("/payments/" + payment.id + "/" + command, payment.merchant.auth(UUID.randomUUID().toString()), "{}");
        }

        private Http.Response send(String path, Map<String, String> headers, String body) {
            Http.Response response = http().post(path, headers, body);
            sent.add(new Sent(path, headers, body, response));
            Statistics.label("responses").collect(path.replaceAll("[0-9a-f-]{36}", "{id}") + " " + response.status());
            return response;
        }

        private List<Payment> candidates(Predicate<Payment> fits) {
            return payments.stream().filter(fits).toList();
        }

        private boolean inState(Payment payment, String... states) {
            return Set.of(states).contains(getPayment(payment.merchant, payment.id).string("state"));
        }
    }

    /**
     * Whether a PSP call for the payment is in flight or of unknown outcome, so the sweeper can
     * still move it with the clock stopped. A <i>processing</i> debit, a payer at step up and a
     * refund the PSP has <i>accepted</i> (still <i>requested</i>, with the PSP's reference) wait on
     * the clock instead.
     */
    static boolean pspCallOutstanding(String look) {
        for (String part : look.split(" ")) {
            String state = part.substring(part.indexOf(':') + 1);
            if (UNKNOWN_TWINS.containsKey(state) || state.endsWith("_unknown") || state.equals("requested")) {
                return true;
            }
        }
        return false;
    }

    static boolean resolved(String look) {
        String[] parts = look.split(" ");
        if (!RESOLVED.contains(parts[0])) {
            return false;
        }
        for (String part : parts) {
            if (part.startsWith("refund:") && !REFUND_RESOLVED.contains(part.substring("refund:".length()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether the request's response was saved under its key (ADR 0007): anything but a retryable
     * answer, a request that failed validation, another merchant's payment, or a key in use.
     */
    static boolean saved(Http.Response response) {
        return response.headers().firstValue("Retry-After").isEmpty()
                && !Set.of(400, 401, 404, 422).contains(response.status());
    }

    static Optional<String> text(JsonNode node) {
        return node.isString() ? Optional.of(node.asString()) : Optional.empty();
    }

    /** The PSP the attempt is pinned to, none if it was never routed (it made no PSP call). */
    static Optional<Simulators.Simulator> pinnedTo(JsonNode attempt) {
        JsonNode name = attempt.path("psp");
        if (!name.isString()) {
            return Optional.empty();
        }
        Simulators.Simulator psp = PSPS.get(name.asString());
        if (psp == null) {
            throw new AssertionError("attempt pinned to an unknown PSP: " + attempt);
        }
        return Optional.of(psp);
    }

    /** Every PSP but the one that holds the record answers 404 for it: nothing ever moved to another. */
    static void assertNoOtherPspHasIt(Simulators.Simulator holder, String path, String as) {
        PSPS.values().stream()
                .filter(psp -> psp != holder)
                .forEach(other -> assertThat(new Http(other.url()).get(path).status())
                        .as("%s, at %s too", as, other.name())
                        .isEqualTo(404));
    }

    static Http.Response pspPayment(Simulators.Simulator psp, String attemptId) {
        return new Http(psp.url()).get("/v1/payments/" + attemptId);
    }

    static Http.Response pspRefund(Simulators.Simulator psp, String refundId) {
        return new Http(psp.url()).get("/v1/refunds/" + refundId);
    }

    static <T> T pick(List<T> from, int choice) {
        return from.get(choice % from.size());
    }

    /** One of the weighted values, by a free choice. */
    static <T> T pickWeighted(List<Tuple.Tuple2<Integer, T>> weighted, int choice) {
        int total = weighted.stream().mapToInt(Tuple.Tuple2::get1).sum();
        int at = choice % total;
        for (Tuple.Tuple2<Integer, T> value : weighted) {
            at -= value.get1();
            if (at < 0) {
                return value.get2();
            }
        }
        throw new IllegalStateException("unreachable");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
