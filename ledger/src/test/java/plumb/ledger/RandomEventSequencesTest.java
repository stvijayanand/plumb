package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.LongStream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.statistics.Statistics;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import plumb.outbox.Outbox;
import plumb.outbox.OutboxEvent;
import plumb.testsupport.PlumbPostgres;

/**
 * Phase 2 gate evidence (#80): random sequences of business events across three merchants and
 * both PSPs (authorizations, full and partial captures, late captures, ACH debits, voids, expiry
 * runs, refunds, payer ACH returns, single and batch settlement lines, maturation runs and reserve
 * releases) keep every ledger invariant, and replaying any prefix of a sequence changes nothing.
 * Every entry posted has exactly one {@code ledger.entries} event in the outbox (#92).
 *
 * <p>Each sequence ends by settling everything: it voids the authorizations it never captured,
 * settles every capture and nets every refund and payer ACH return, then moves the simulated
 * clock past every maturity date and reserve release date and runs both. The clock only moves
 * forward, as the simulated clock does (ADR 0015).
 *
 * <p>jqwik runs outside Spring's test support, so the class starts the same application {@link
 * LedgerTestBase} does, once, against the shared Postgres container.
 */
class RandomEventSequencesTest {

    /** Far past every other test's dates, so their entries never fall due in a sequence's runs. */
    static final LocalDate START = LocalDate.parse("2031-03-03");

    static final List<String> PSPS = List.of("psp-a", "psp-b");

    /**
     * Midway, at a random step, a random prefix of the events so far is replayed, while money is
     * still unsettled, maturing and held in reserve; at the end, another. The invariants that
     * always hold are checked after the random steps, before everything settles, and again at the
     * end.
     */
    @Property(tries = 100)
    void everySequenceKeepsTheLedgersInvariants(
            @ForAll("sequences") List<Step> steps,
            @ForAll @IntRange(min = 0, max = 1_000) int replayedAfterStep,
            @ForAll @IntRange(min = 0, max = 1_000) int replayedMidway,
            @ForAll @IntRange(min = 0, max = 1_000) int replayedAtTheEnd) {
        LedgerInvariants invariants = new LedgerInvariants(Spring.JDBC);
        LedgerInvariants.Snapshot before = invariants.snapshot();
        Simulation simulation = new Simulation();

        for (int i = 0; i < steps.size(); i++) {
            simulation.take(steps.get(i));
            if (i == replayedAfterStep % steps.size()) {
                assertReplayingChangesNothing(invariants, simulation.events, replayedMidway);
            }
        }
        invariants.assertAlwaysHold(before);
        simulation.settleEverything();

        invariants.assertAlwaysHold(before);
        invariants.assertSettled(before, simulation.merchants);
        assertReplayingChangesNothing(invariants, simulation.events, replayedAtTheEnd);
        assertOneEventPerEntry(simulation);
    }

    /**
     * Every entry posted has exactly one event, its {@code event_id} the entry id: each
     * merchant's in the order they were posted, numbered from 1 with no gap, so no replay wrote
     * one; a settlement line's own entry, keyed {@code platform}.
     */
    private static void assertOneEventPerEntry(Simulation simulation) {
        for (String merchantId : simulation.merchants) {
            List<OutboxEvent> events =
                    Spring.OUTBOX.events(EntryEvents.AGGREGATE_TYPE, merchantId);
            assertThat(events)
                    .as("merchant %s's events", merchantId)
                    .extracting(OutboxEvent::eventId)
                    .containsExactlyElementsOf(
                            simulation.posted.stream()
                                    .filter(e -> EntryEvents.key(e).equals(merchantId))
                                    .map(e -> e.id().value())
                                    .toList());
            assertThat(events)
                    .extracting(OutboxEvent::aggregateVersion)
                    .containsExactlyElementsOf(
                            LongStream.rangeClosed(1, events.size()).boxed().toList());
        }
        List<Entry> platformEntries =
                simulation.posted.stream()
                        .filter(e -> EntryEvents.key(e).equals(Account.PLATFORM))
                        .toList();
        for (Entry entry : platformEntries) {
            assertThat(Spring.OUTBOX.event(entry.id().value()))
                    .as("the event for %s", entry.businessKey())
                    .hasValueSatisfying(event -> assertThat(event.key()).isEqualTo(Account.PLATFORM));
        }
        int merchantEvents =
                simulation.merchants.stream()
                        .mapToInt(m -> Spring.OUTBOX.events(EntryEvents.AGGREGATE_TYPE, m).size())
                        .sum();
        assertThat(platformEntries.size() + merchantEvents)
                .as("events, one per entry posted")
                .isEqualTo(simulation.posted.size());
    }

    /** Replays a prefix of the events, its length chosen by {@code choice}: none of them posts. */
    private static void assertReplayingChangesNothing(
            LedgerInvariants invariants, List<Event> events, int choice) {
        List<Event> prefix = List.copyOf(events.subList(0, choice % (events.size() + 1)));
        LedgerInvariants.State state = invariants.state();
        for (Event event : prefix) {
            assertThat(inTransaction(() -> event.recordIn(Spring.LEDGER)))
                    .as("replaying %s", event)
                    .noneMatch(RandomEventSequencesTest::posted);
        }
        assertThat(invariants.state()).as("the ledger after replaying").isEqualTo(state);
    }

    /** Whether the call wrote its entry: posted, or posted as a late capture. */
    static boolean posted(Recorded recorded) {
        return recorded.outcome() == Recorded.Outcome.POSTED
                || recorded.outcome() == Recorded.Outcome.POSTED_AS_LATE_CAPTURE;
    }

    @Provide
    Arbitrary<List<Step>> sequences() {
        Arbitrary<Kind> kinds =
                Arbitraries.frequency(
                        List.of(
                                Tuple.of(6, Kind.AUTHORIZE),
                                Tuple.of(6, Kind.CAPTURE),
                                Tuple.of(4, Kind.ACH_SUCCEEDED),
                                Tuple.of(2, Kind.VOID),
                                Tuple.of(1, Kind.EXPIRE),
                                Tuple.of(5, Kind.REFUND),
                                Tuple.of(3, Kind.PAYER_ACH_RETURN),
                                Tuple.of(4, Kind.SETTLE),
                                Tuple.of(2, Kind.MATURE),
                                Tuple.of(1, Kind.RELEASE_RESERVE),
                                Tuple.of(3, Kind.ADVANCE_CLOCK)));
        Arbitrary<Integer> choices = Arbitraries.integers().between(0, 1_000_000);
        return Combinators.combine(kinds, choices, choices, choices, choices)
                .as(Step::new)
                .list()
                .ofMinSize(20)
                .ofMaxSize(80);
    }

    enum Kind {
        AUTHORIZE,
        CAPTURE,
        ACH_SUCCEEDED,
        VOID,
        EXPIRE,
        REFUND,
        PAYER_ACH_RETURN,
        SETTLE,
        MATURE,
        RELEASE_RESERVE,
        ADVANCE_CLOCK
    }

    /**
     * What happens next, and four free choices the simulation reads it with: which merchant, PSP
     * or payment, which amount, which fees, which items a line nets. A step that finds nothing to
     * act on (a capture with no authorization) is skipped.
     */
    record Step(Kind kind, int a, int b, int c, int d) {}

    /** A business event as the ledger's caller records it: one call, in a transaction of its own. */
    sealed interface Event {

        List<Recorded> recordIn(Ledger ledger);
    }

    record Authorize(Authorization authorization) implements Event {
        @Override
        public List<Recorded> recordIn(Ledger ledger) {
            return List.of(ledger.recordAuthorization(authorization));
        }
    }

    record CaptureCard(Capture capture) implements Event {
        @Override
        public List<Recorded> recordIn(Ledger ledger) {
            return List.of(ledger.recordCapture(capture));
        }
    }

    record AchSucceeded(Capture capture) implements Event {
        @Override
        public List<Recorded> recordIn(Ledger ledger) {
            return List.of(ledger.recordAchSucceeded(capture));
        }
    }

    record VoidAuthorization(String paymentId) implements Event {
        @Override
        public List<Recorded> recordIn(Ledger ledger) {
            return List.of(ledger.recordVoid(paymentId));
        }
    }

    record Expire(Instant asOf) implements Event {
        @Override
        public List<Recorded> recordIn(Ledger ledger) {
            return ledger.expirePendingEntries(asOf);
        }
    }

    record RecordRefund(Refund refund) implements Event {
        @Override
        public List<Recorded> recordIn(Ledger ledger) {
            return List.of(ledger.recordRefund(refund));
        }
    }

    record RecordPayerAchReturn(PayerAchReturn achReturn) implements Event {
        @Override
        public List<Recorded> recordIn(Ledger ledger) {
            return List.of(ledger.recordPayerAchReturn(achReturn));
        }
    }

    record Settle(SettlementLine line) implements Event {
        @Override
        public List<Recorded> recordIn(Ledger ledger) {
            return ledger.recordSettlementLine(line);
        }
    }

    record SettleBatch(BatchSettlementLine line) implements Event {
        @Override
        public List<Recorded> recordIn(Ledger ledger) {
            return ledger.recordSettlementLine(line);
        }
    }

    record Mature(LocalDate date) implements Event {
        @Override
        public List<Recorded> recordIn(Ledger ledger) {
            return ledger.runMaturation(date);
        }
    }

    record ReleaseReserve(LocalDate date) implements Event {
        @Override
        public List<Recorded> recordIn(Ledger ledger) {
            return ledger.releaseRiskReserve(date);
        }
    }

    /**
     * Turns steps into events a PSP could have sent, given what has happened so far, records each
     * and remembers it. It tracks only what choosing the next event needs: which payments are
     * authorized, captured, settled and reversed, and which reversals no line has netted yet.
     */
    private static final class Simulation {

        final List<String> merchants = new ArrayList<>();
        final List<Event> events = new ArrayList<>();
        /** Every entry the events posted, in the order they were posted. */
        final List<Entry> posted = new ArrayList<>();

        private final String run = UUID.randomUUID().toString();
        private final Map<String, CaptureTerms> terms = new HashMap<>();
        private final Map<String, Authorization> authorized = new LinkedHashMap<>();
        private final Map<String, Capture> captured = new LinkedHashMap<>();
        private final Set<String> ach = new LinkedHashSet<>();
        private final Set<String> achReturned = new LinkedHashSet<>();
        private final Map<String, Long> reversed = new HashMap<>();
        private final Set<String> unsettled = new LinkedHashSet<>();
        private final List<Refund> unnettedRefunds = new ArrayList<>();
        private final List<PayerAchReturn> unnettedAchReturns = new ArrayList<>();
        private LocalDate today = START;
        private int ids;

        Simulation() {
            // A new merchant, an established one, and one in between.
            List<CaptureTerms> tiers =
                    List.of(
                            new CaptureTerms(7, new BigDecimal("10")),
                            new CaptureTerms(2, BigDecimal.ZERO),
                            new CaptureTerms(5, new BigDecimal("2.5")));
            for (CaptureTerms tier : tiers) {
                String merchantId = newId("merchant");
                inTransaction(() -> Spring.LEDGER.openMerchantAccounts(merchantId));
                merchants.add(merchantId);
                terms.put(merchantId, tier);
            }
        }

        void take(Step step) {
            switch (step.kind()) {
                case AUTHORIZE -> {
                    Authorization authorization =
                            new Authorization(
                                    newId("payment"),
                                    pick(merchants, step.a()),
                                    pick(PSPS, step.b()),
                                    amount(step.c()),
                                    now().plus(Duration.ofHours(1 + step.d() % 240)));
                    record(new Authorize(authorization));
                    authorized.put(authorization.paymentId(), authorization);
                }
                case CAPTURE -> {
                    // Voided and expired authorizations too: those post as late captures.
                    List<Authorization> uncaptured =
                            authorized.values().stream()
                                    .filter(a -> !captured.containsKey(a.paymentId()))
                                    .toList();
                    if (uncaptured.isEmpty()) {
                        return;
                    }
                    Authorization authorization = pick(uncaptured, step.a());
                    long amount =
                            step.b() % 2 == 0
                                    ? authorization.amount()
                                    : 1 + step.c() % authorization.amount();
                    capture(
                            authorization.paymentId(),
                            authorization.merchantId(),
                            authorization.psp(),
                            amount,
                            step.d(),
                            true);
                }
                case ACH_SUCCEEDED ->
                        capture(
                                newId("payment"),
                                pick(merchants, step.a()),
                                pick(PSPS, step.b()),
                                amount(step.c()),
                                step.d(),
                                false);
                case VOID -> {
                    // Captured ones too: the void then finds the pending entry closed.
                    if (!authorized.isEmpty()) {
                        record(new VoidAuthorization(pick(List.copyOf(authorized.keySet()), step.a())));
                    }
                }
                case EXPIRE -> record(new Expire(now()));
                case REFUND -> {
                    List<String> refundable =
                            captured.keySet().stream().filter(p -> unreversed(p) > 0).toList();
                    if (refundable.isEmpty()) {
                        return;
                    }
                    String paymentId = pick(refundable, step.a());
                    // Half refund all that is left: more than the merchant's share, by the fee.
                    long amount =
                            step.b() % 2 == 0
                                    ? unreversed(paymentId)
                                    : 1 + step.c() % unreversed(paymentId);
                    Refund refund = new Refund(newId("refund"), paymentId, amount);
                    record(new RecordRefund(refund));
                    reversed.merge(paymentId, refund.amount(), Long::sum);
                    unnettedRefunds.add(refund);
                }
                case PAYER_ACH_RETURN -> {
                    List<String> returnable =
                            ach.stream()
                                    .filter(p -> !achReturned.contains(p) && unreversed(p) > 0)
                                    .toList();
                    if (returnable.isEmpty()) {
                        return;
                    }
                    String paymentId = pick(returnable, step.a());
                    PayerAchReturn achReturn = new PayerAchReturn(paymentId, unreversed(paymentId));
                    record(new RecordPayerAchReturn(achReturn));
                    achReturned.add(paymentId);
                    reversed.merge(paymentId, achReturn.amount(), Long::sum);
                    unnettedAchReturns.add(achReturn);
                }
                case SETTLE -> {
                    String psp = pick(PSPS, step.a());
                    Random captures = new Random(step.b());
                    Random reversals = new Random(step.c());
                    settle(
                            psp,
                            unsettled(psp).stream().filter(p -> captures.nextBoolean()).toList(),
                            unnettedRefunds(psp).stream().filter(r -> reversals.nextBoolean()).toList(),
                            unnettedAchReturns(psp).stream()
                                    .filter(r -> reversals.nextBoolean())
                                    .toList(),
                            step.d() % 2 == 0);
                }
                case MATURE -> record(new Mature(today));
                case RELEASE_RESERVE -> record(new ReleaseReserve(today));
                case ADVANCE_CLOCK -> today = today.plusDays(1 + step.a() % 10);
            }
        }

        /**
         * Voids every authorization never captured, settles every capture and nets every reversal,
         * then moves the clock past every maturity date and reserve release date and runs both.
         */
        void settleEverything() {
            for (String paymentId : authorized.keySet()) {
                if (!captured.containsKey(paymentId)) {
                    record(new VoidAuthorization(paymentId));
                }
            }
            for (String psp : PSPS) {
                List<String> captures = unsettled(psp);
                List<Refund> refunds = unnettedRefunds(psp);
                List<PayerAchReturn> achReturns = unnettedAchReturns(psp);
                if (!settle(psp, captures, refunds, achReturns, false)) {
                    // The items net to nothing at all: one line each, which always moves money.
                    captures.forEach(p -> settle(psp, List.of(p), List.of(), List.of(), true));
                    refunds.forEach(r -> settle(psp, List.of(), List.of(r), List.of(), false));
                    achReturns.forEach(r -> settle(psp, List.of(), List.of(), List.of(r), false));
                }
            }
            today = today.plusDays(Ledger.RESERVE_HELD_FOR_DAYS + 15);
            record(new Mature(today));
            record(new ReleaseReserve(today));
        }

        private void capture(
                String paymentId, String merchantId, String psp, long amount, int fees, boolean card) {
            // PSP fee up to 3%, platform fee up to 5%: either may be the larger, or both zero.
            Capture capture =
                    new Capture(
                            paymentId,
                            merchantId,
                            psp,
                            amount,
                            amount * ((fees / 4) % 6) / 100,
                            amount * (fees % 4) / 100,
                            today,
                            terms.get(merchantId));
            List<Recorded> recorded = record(card ? new CaptureCard(capture) : new AchSucceeded(capture));
            assertThat(recorded.getFirst()).matches(RandomEventSequencesTest::posted);
            captured.put(paymentId, capture);
            if (!card) {
                ach.add(paymentId);
            }
            unsettled.add(paymentId);
        }

        /**
         * Records a settlement line for the items, with the net the PSP would pay, unless there are
         * none or they move no money at all, which the ledger refuses.
         *
         * @return whether it recorded a line
         */
        private boolean settle(
                String psp,
                List<String> captures,
                List<Refund> refunds,
                List<PayerAchReturn> achReturns,
                boolean asSingleLine) {
            long net = 0;
            long margin = 0;
            for (String paymentId : captures) {
                Capture capture = captured.get(paymentId);
                net += capture.amount() - capture.pspFee();
                margin += capture.platformFee() - capture.pspFee();
            }
            net -= refunds.stream().mapToLong(Refund::amount).sum();
            net -= achReturns.stream().mapToLong(PayerAchReturn::amount).sum();
            if (captures.isEmpty() && refunds.isEmpty() && achReturns.isEmpty()
                    || net == 0 && margin == 0) {
                return false;
            }
            String lineId = newId("line");
            record(
                    asSingleLine && captures.size() == 1 && refunds.isEmpty() && achReturns.isEmpty()
                            ? new Settle(new SettlementLine(lineId, psp, captures.getFirst(), net, today))
                            : new SettleBatch(
                                    new BatchSettlementLine(
                                            lineId, psp, captures, refunds, achReturns, net, today)));
            captures.forEach(unsettled::remove);
            unnettedRefunds.removeAll(refunds);
            unnettedAchReturns.removeAll(achReturns);
            return true;
        }

        private List<Recorded> record(Event event) {
            List<Recorded> recorded = inTransaction(() -> event.recordIn(Spring.LEDGER));
            events.add(event);
            recorded.stream()
                    .filter(RandomEventSequencesTest::posted)
                    .map(Recorded::entry)
                    .forEach(posted::add);
            recorded.forEach(Simulation::collectStatistics);
            return recorded;
        }

        /** What the entries posted covered, reported after the run as evidence of what was tried. */
        private static void collectStatistics(Recorded recorded) {
            if (!posted(recorded)) {
                Statistics.label("not posted").collect(recorded.outcome());
                return;
            }
            Entry entry = recorded.entry();
            Statistics.label("entries posted").collect(entry.kind());
            if (recorded.outcome() == Recorded.Outcome.POSTED_AS_LATE_CAPTURE) {
                Statistics.label("cases").collect("late capture");
            }
            for (Line line : entry.lines()) {
                if (line.account().type() == AccountType.DUE_FROM_MERCHANT) {
                    Statistics.label("cases")
                            .collect(
                                    entry.kind()
                                            + (line.side() == Side.DEBIT
                                                    ? " into due from merchant"
                                                    : " repays due from merchant"));
                }
            }
        }

        private long unreversed(String paymentId) {
            return captured.get(paymentId).amount() - reversed.getOrDefault(paymentId, 0L);
        }

        private List<String> unsettled(String psp) {
            return unsettled.stream().filter(p -> captured.get(p).psp().equals(psp)).toList();
        }

        private List<Refund> unnettedRefunds(String psp) {
            return unnettedRefunds.stream()
                    .filter(r -> captured.get(r.paymentId()).psp().equals(psp))
                    .toList();
        }

        private List<PayerAchReturn> unnettedAchReturns(String psp) {
            return unnettedAchReturns.stream()
                    .filter(r -> captured.get(r.paymentId()).psp().equals(psp))
                    .toList();
        }

        private Instant now() {
            return today.atTime(12, 0).toInstant(ZoneOffset.UTC);
        }

        private String newId(String kind) {
            return kind + "-" + run + "-" + ++ids;
        }

        private static long amount(int choice) {
            return 100 + choice % 500_000;
        }

        private static <T> T pick(List<T> from, int choice) {
            return from.get(choice % from.size());
        }
    }

    private static <T> T inTransaction(Supplier<T> work) {
        return Spring.TRANSACTIONS.execute(status -> work.get());
    }

    private static void inTransaction(Runnable work) {
        Spring.TRANSACTIONS.executeWithoutResult(status -> work.run());
    }

    /** The ledger application, started the first time a property needs it. */
    private static final class Spring {

        static final ConfigurableApplicationContext CONTEXT = start();
        static final Ledger LEDGER = CONTEXT.getBean(Ledger.class);
        static final TransactionTemplate TRANSACTIONS = CONTEXT.getBean(TransactionTemplate.class);
        static final JdbcClient JDBC = CONTEXT.getBean(JdbcClient.class);
        static final Outbox OUTBOX = CONTEXT.getBean(Outbox.class);

        private static ConfigurableApplicationContext start() {
            Map<String, Object> properties = new HashMap<>();
            PlumbPostgres.registerProperties((name, value) -> properties.put(name, value.get()));
            properties.put(
                    "plumb.ledger.authorization-grace-period",
                    LedgerTestBase.AUTHORIZATION_GRACE_PERIOD);
            return new SpringApplicationBuilder(LedgerTestBase.TestApplication.class)
                    .web(WebApplicationType.NONE)
                    .bannerMode(Banner.Mode.OFF)
                    .properties(properties)
                    .run();
        }
    }
}
