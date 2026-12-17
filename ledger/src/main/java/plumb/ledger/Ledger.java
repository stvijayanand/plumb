package plumb.ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import plumb.outbox.Outbox;

/**
 * The ledger's public interface (design doc section 5, ADR 0004). Callers record business events;
 * the ledger turns each into a balanced entry. It is the only code that writes ledger entries.
 *
 * <p>Every operation joins the caller's transaction, and fails if there is none. The ledger never
 * commits: the entry commits or rolls back with whatever else the caller wrote.
 *
 * <p>Callers' transactions run at READ COMMITTED, Postgres's default: an entry that loses a race on
 * a unique constraint re-reads the winner, which a REPEATABLE READ snapshot would not show.
 *
 * <p>Each entry the ledger writes gets one {@code ledger.entries} event in the outbox, appended as
 * the recording's last write (ADR 0009, #92); a call that writes no entry writes no event. Callers
 * never write ledger events themselves.
 *
 * <p>Recording an event the journal already holds returns the existing entry as {@link
 * Recorded.Outcome#ALREADY_POSTED}; the same entry id with a different payload is an {@link
 * EntryConflictException}. All amounts are integer cents.
 */
@Transactional(propagation = Propagation.MANDATORY)
public class Ledger {

    private final Journal journal;
    private final LedgerProperties properties;
    private final Outbox outbox;

    Ledger(Journal journal, LedgerProperties properties, Outbox outbox) {
        this.journal = journal;
        this.properties = properties;
        this.outbox = outbox;
    }

    /**
     * Opens a merchant's seven accounts: unsettled, maturing, available, risk reserve, payouts in
     * transit, due from merchant and merchant losses. Opening them again changes nothing.
     */
    public void openMerchantAccounts(String merchantId) {
        for (AccountType type : AccountType.values()) {
            if (type.owner() == AccountType.Owner.MERCHANT) {
                journal.open(Account.merchant(merchantId, type));
            }
        }
    }

    /**
     * Records a card authorization as a pending entry: Dr PSP clearing / Cr unsettled, gross. It
     * expires the configured grace period after the PSP's authorization expiry. It counts toward
     * unsettled's pending totals only, and takes no lock on PSP clearing's balance row.
     */
    public Recorded recordAuthorization(Authorization authorization) {
        String businessKey = authorization.businessKey();
        Line debit =
                new Line(Account.pspClearing(authorization.psp()), Side.DEBIT, authorization.amount());
        Line credit =
                new Line(
                        Account.unsettled(authorization.merchantId()),
                        Side.CREDIT,
                        authorization.amount());
        return record(
                new Journal.NewEntry(
                        EntryId.forBusinessKey(businessKey),
                        businessKey,
                        EntryKind.AUTHORIZATION,
                        authorization.payloadHash(),
                        Optional.empty(),
                        Optional.of(
                                authorization
                                        .pspAuthorizationExpiresAt()
                                        .plus(properties.authorizationGracePeriod())),
                        List.of(debit, credit)),
                Optional.empty());
    }

    /**
     * Records a void of the payment's authorization: closes its pending entry and posts nothing.
     * The void entry's lines repeat the pending entry's, and the hold leaves unsettled's pending
     * totals. Like the authorization, it takes no lock on PSP clearing's balance row. If a capture
     * or the expiry job closed the pending entry first, the result is {@link
     * Recorded.Outcome#PENDING_ENTRY_ALREADY_CLOSED}.
     *
     * @throws PendingEntryNotFoundException if the payment's authorization was never recorded
     */
    public Recorded recordVoid(String paymentId) {
        String pendingKey = BusinessKeys.authorization(paymentId);
        Entry pending =
                journal.entry(EntryId.forBusinessKey(pendingKey))
                        .orElseThrow(() -> new PendingEntryNotFoundException(pendingKey));
        String businessKey = BusinessKeys.voidOf(paymentId);
        return record(
                new Journal.NewEntry(
                        EntryId.forBusinessKey(businessKey),
                        businessKey,
                        EntryKind.VOID,
                        Hashing.payloadHash("void", paymentId),
                        Optional.of(pending.id()),
                        Optional.empty(),
                        pending.lines()),
                Optional.of(pending));
    }

    /**
     * Expires pending entries as of {@code asOf}, which the caller reads from the simulated clock:
     * the ledger never reads the system clock (ADRs 0013 and 0015). Each open pending entry whose
     * {@code expires_at} is before {@code asOf} gets a void entry, {@code payment:<id>:expiry}, that
     * closes it and posts nothing, as {@link #recordVoid} does. Rerunning posts nothing new: the
     * entries it voided are no longer open.
     *
     * <p>All the voids are written first and the balance rows locked last, so a run waiting on a
     * capture's insert holds no balance-row lock that capture needs.
     *
     * @return one result per pending entry it found open: {@link Recorded.Outcome#POSTED}; {@link
     *     Recorded.Outcome#PENDING_ENTRY_ALREADY_CLOSED} if a capture or void closed it meanwhile;
     *     or {@link Recorded.Outcome#ALREADY_POSTED} if a concurrent expiry run voided it first
     */
    public List<Recorded> expirePendingEntries(Instant asOf) {
        Postings postings = new Postings();
        List<Recorded> results = new ArrayList<>();
        for (Entry pending : journal.openPendingEntriesExpiredBefore(asOf)) {
            String businessKey = BusinessKeys.expiryOf(pending.businessKey());
            results.add(
                    postings.write(
                            new Journal.NewEntry(
                                    EntryId.forBusinessKey(businessKey),
                                    businessKey,
                                    EntryKind.VOID,
                                    Hashing.payloadHash("expiry", pending.businessKey()),
                                    Optional.of(pending.id()),
                                    Optional.empty(),
                                    pending.lines()),
                            Optional.of(pending)));
        }
        postings.apply();
        postings.publish();
        return results;
    }

    /**
     * Records a card capture: one posted entry with the captured amount and both fees (see {@link
     * Capture}), which closes the payment's authorization pending entry. A partial capture closes
     * it too: the remainder lapses, as with TigerBeetle's partial post, and the whole hold leaves
     * unsettled's pending totals.
     *
     * <p>If the pending entry was already voided or expired, the PSP has still moved the money, so
     * the capture posts with no pending entry to close: {@link
     * Recorded.Outcome#POSTED_AS_LATE_CAPTURE} (ADR 0004). If another entry closes the pending entry
     * while this capture is being recorded, the capture loses on UNIQUE (pending_entry_id) and the
     * result is {@link Recorded.Outcome#PENDING_ENTRY_ALREADY_CLOSED}; recording it again then posts
     * it as a late capture.
     *
     * <p>The capture locks the balance rows it posts to, PSP clearing and platform fee revenue
     * among them, as late as it can: after every check and every journal row is written.
     *
     * @throws PendingEntryNotFoundException if the payment's authorization was never recorded
     * @throws CaptureRejectedException if the capture is for more than the authorization, or for a
     *     different merchant or PSP; nothing is posted
     */
    public Recorded recordCapture(Capture capture) {
        String pendingKey = BusinessKeys.authorization(capture.paymentId());
        Entry pending =
                journal.entry(EntryId.forBusinessKey(pendingKey))
                        .orElseThrow(() -> new PendingEntryNotFoundException(pendingKey));
        checkFits(capture, pending);
        if (journal.closingEntry(pending.id()).isEmpty()) {
            return recordCapture(capture, "card", Optional.of(pending));
        }
        // Closed already: by a void or the expiry job, or by this capture, recorded before. The
        // payload hash is the same either way, so a replay of either finds the entry posted.
        Recorded late = recordCapture(capture, "card", Optional.empty());
        return late.outcome() == Recorded.Outcome.POSTED
                ? new Recorded(Recorded.Outcome.POSTED_AS_LATE_CAPTURE, late.entry())
                : late;
    }

    /**
     * Records an ACH debit that succeeded: a capture with no pending entry, since ACH has no
     * authorization. It posts the same lines as a card capture and stores the same capture record.
     */
    public Recorded recordAchSucceeded(Capture capture) {
        return recordCapture(capture, "ach", Optional.empty());
    }

    private Recorded recordCapture(Capture capture, String method, Optional<Entry> pending) {
        Account pspClearing = Account.pspClearing(capture.psp());
        Account unsettled = Account.unsettled(capture.merchantId());
        List<Line> lines = new ArrayList<>();
        lines.add(new Line(pspClearing, Side.DEBIT, capture.amount()));
        lines.add(new Line(unsettled, Side.CREDIT, capture.amount()));
        if (capture.platformFee() > 0) {
            lines.add(new Line(unsettled, Side.DEBIT, capture.platformFee()));
            lines.add(new Line(Account.platformFeeRevenue(), Side.CREDIT, capture.platformFee()));
        }
        if (capture.pspFee() > 0) {
            lines.add(new Line(Account.pspFeeExpense(), Side.DEBIT, capture.pspFee()));
            lines.add(new Line(pspClearing, Side.CREDIT, capture.pspFee()));
        }
        String businessKey = capture.businessKey();
        EntryId id = EntryId.forBusinessKey(businessKey);
        CaptureRecord record =
                new CaptureRecord(
                        capture.paymentId(),
                        capture.merchantId(),
                        id,
                        capture.capturedOn(),
                        capture.maturityDate(),
                        capture.terms().reservePercentage(),
                        CaptureRecord.Location.UNSETTLED,
                        capture.amount() - capture.platformFee());
        return record(
                new Journal.NewEntry(
                        id,
                        businessKey,
                        EntryKind.CAPTURE,
                        capture.payloadHash(method),
                        pending.map(Entry::id),
                        Optional.empty(),
                        lines),
                pending,
                () -> journal.insertCapture(record));
    }

    /**
     * A capture posts no more than its pending entry's amount, to the same accounts (design doc
     * section 5). A pending entry is never changed, so this needs no lock on it; if another entry
     * closes it meanwhile, UNIQUE (pending_entry_id) stops the capture's insert.
     */
    private static void checkFits(Capture capture, Entry pending) {
        Line held = line(pending, Side.DEBIT);
        Account heldCredit = line(pending, Side.CREDIT).account();
        if (!held.account().equals(Account.pspClearing(capture.psp()))
                || !heldCredit.equals(Account.unsettled(capture.merchantId()))) {
            throw new CaptureRejectedException(
                    capture.paymentId(),
                    "it is against "
                            + capture.psp()
                            + " and merchant "
                            + capture.merchantId()
                            + ", but the authorization is against "
                            + held.account().owner()
                            + " and merchant "
                            + heldCredit.owner());
        }
        if (capture.amount() > held.amount()) {
            throw new CaptureRejectedException(
                    capture.paymentId(),
                    capture.amount() + " is more than the authorized " + held.amount());
        }
    }

    /** A pending entry's line on {@code side}: it has one line on each. */
    private static Line line(Entry entry, Side side) {
        return entry.lines().stream().filter(l -> l.side() == side).findFirst().orElseThrow();
    }

    /**
     * Records a PSP settlement line that covers a single capture: a batch line of one capture,
     * posted as {@link #recordSettlementLine(BatchSettlementLine)} posts it. For the $1,000
     * example, the line's entry is Dr FBO cash / Cr PSP clearing 970 and Dr operating cash / Cr FBO
     * cash 10; the merchant's is Dr unsettled 960 / Cr risk reserve 96 / Cr maturing 864.
     *
     * @return the line's entry, then the merchant's, if the merchant's net is more than zero
     * @throws SettlementRejectedException as for a batch line
     */
    public List<Recorded> recordSettlementLine(SettlementLine line) {
        return recordSettlementLine(line.asBatch());
    }

    /**
     * Records a PSP settlement line that covers a batch of captures, possibly for several
     * merchants, net of PSP fees, refunds and payer ACH returns (design doc section 4, ADR 0014):
     *
     * <ul>
     *   <li>the line's entry, {@code settlement:<line id>}: Dr FBO cash / Cr PSP clearing for the
     *       line's net, flipped if the net is negative, and the margin sweep, Dr operating cash /
     *       Cr FBO cash for the captures' platform fees minus their PSP fees (flipped if the PSP
     *       fees are the larger)
     *   <li>one entry per merchant with captures in the line, {@code settlement:<line id>:<merchant
     *       id>}: Dr unsettled for the captures' shares of it (each capture's amount less the
     *       platform fee, less what refunds and payer ACH returns took from it); Cr due from
     *       merchant for as much of that as the merchant owes, with Dr operating cash / Cr FBO
     *       cash for the same amount (ADR 0006); Cr risk reserve for the holdbacks; Cr maturing
     *       with the rest, each capture's in the maturity bucket for its maturity date, or Cr
     *       available for a capture whose maturity date has arrived by the day the line settled
     * </ul>
     *
     * <p>What the merchant owes is repaid before anything reaches risk reserve or maturing (ADR
     * 0014), out of the shares of the captures closest to payout first: soonest maturity date,
     * then payment id. Each capture's holdback is its reserve percentage of what is left of its
     * share, rounded half up to the cent, so it is net of the platform fee, of same-batch refunds
     * and payer ACH returns on that payment and of what it repaid, and never below zero. The
     * holdbacks are released 30 calendar days after the line settled (see {@link
     * #releaseRiskReserve}). A refund or payer ACH return the line nets was posted when it was
     * recorded, so the line's merchant entries post nothing for it: it already took from its
     * payment's share, and the waterfall from other captures' shares, so the line only nets it in
     * the FBO line.
     *
     * <p>The line takes its locks before it reads the capture records and what each merchant
     * owes, since a refund changes both under its locks: PSP clearing, FBO cash, operating cash
     * and each merchant's unsettled, maturing, available, risk reserve and due from merchant, in
     * one call, in account-id order.
     *
     * <p>The capture records move to maturing or available. Replaying the line posts nothing new
     * and returns the entries already posted.
     *
     * @return the line's entry, then each merchant's with anything to post, in merchant-id order
     * @throws SettlementWithoutItemDetailException if the line has no captures, no refunds and no
     *     payer ACH returns
     * @throws SettlementRejectedException if a capture was never captured, was captured through
     *     another PSP or is already settled by another line; a refund or payer ACH return was never
     *     recorded, was recorded for another payment or amount, or went through another PSP; an
     *     item appears
     *     twice; or the line's net isn't the items' net. When another line settles the same capture
     *     concurrently, this is thrown after the line's entry is written, so the caller's
     *     transaction must roll back (as Spring's does on any runtime exception) for nothing to
     *     post
     */
    public List<Recorded> recordSettlementLine(BatchSettlementLine line) {
        if (line.captures().isEmpty() && line.refunds().isEmpty() && line.achReturns().isEmpty()) {
            throw new SettlementWithoutItemDetailException(line.lineId());
        }
        if (line.refunds().stream().map(Refund::refundId).distinct().count()
                != line.refunds().size()) {
            throw new SettlementRejectedException(line.lineId(), "a refund appears twice");
        }
        if (line.achReturns().stream().map(PayerAchReturn::paymentId).distinct().count()
                != line.achReturns().size()) {
            throw new SettlementRejectedException(
                    line.lineId(), "a payer ACH return appears twice");
        }
        if (line.captures().stream().distinct().count() != line.captures().size()) {
            throw new SettlementRejectedException(line.lineId(), "a capture appears twice");
        }
        // Each payment's same-batch refunds and payer ACH returns, which its merchant's entry
        // names in its payload.
        Map<String, Long> sameBatchReversals = new TreeMap<>();
        long reversed = 0;
        for (Refund refund : line.sortedRefunds()) {
            checkNets(
                    line,
                    "refund " + refund.refundId(),
                    refund.businessKey(),
                    refund.payloadHash(),
                    refund.paymentId());
            reversed += refund.amount();
            if (line.captures().contains(refund.paymentId())) {
                sameBatchReversals.merge(refund.paymentId(), refund.amount(), Long::sum);
            }
        }
        for (PayerAchReturn achReturn : line.sortedAchReturns()) {
            checkNets(
                    line,
                    "the payer ACH return of payment " + achReturn.paymentId(),
                    achReturn.businessKey(),
                    achReturn.payloadHash(),
                    achReturn.paymentId());
            reversed += achReturn.amount();
            if (line.captures().contains(achReturn.paymentId())) {
                sameBatchReversals.merge(achReturn.paymentId(), achReturn.amount(), Long::sum);
            }
        }

        // A capture's share of unsettled changes when a refund's waterfall takes from it, under the
        // lock on unsettled, so the line reads the shares only once it holds every lock it needs:
        // in one call, in account-id order, as a refund takes them.
        Set<Long> locks = new TreeSet<>();
        locks.add(accountId(Account.pspClearing(line.psp())));
        locks.add(accountId(Account.fboCash()));
        locks.add(accountId(Account.operatingCash()));
        for (String paymentId : line.captures()) {
            journal.capture(paymentId)
                    .ifPresent(
                            capture -> {
                                for (AccountType type : SETTLEMENT_LOCKS) {
                                    locks.add(
                                            accountId(Account.merchant(capture.merchantId(), type)));
                                }
                            });
        }
        journal.lockBalances(locks);
        // Read under the locks: a duplicate line waits for them, then finds the first one's entry.
        boolean recordedBefore =
                journal.recording(EntryId.forBusinessKey(line.businessKey())).isPresent();

        Map<String, MerchantPart> parts = new TreeMap<>();
        Map<String, CaptureRecord.Location> moves = new TreeMap<>();
        long capturesNet = 0;
        long margin = 0;
        for (String paymentId : line.captures()) {
            CaptureRecord capture = settleable(line, paymentId, recordedBefore);
            Captured captured = captured(capture);
            capturesNet += captured.amount() - captured.pspFee();
            margin += captured.platformFee() - captured.pspFee();
            boolean matured = !capture.maturityDate().isAfter(line.settledOn());
            moves.put(
                    paymentId,
                    matured ? CaptureRecord.Location.AVAILABLE : CaptureRecord.Location.MATURING);
            parts.computeIfAbsent(capture.merchantId(), MerchantPart::new)
                    .add(capture, matured);
        }
        if (capturesNet - reversed != line.net()) {
            throw new SettlementRejectedException(
                    line.lineId(),
                    "its net is "
                            + line.net()
                            + ", but its captures less their PSP fees, its refunds and its payer"
                            + " ACH returns net "
                            + (capturesNet - reversed));
        }
        // What each merchant owes, read under the lock on its due from merchant balance row.
        parts.values()
                .forEach(
                        part ->
                                part.settle(
                                        posted(
                                                Account.merchant(
                                                        part.merchantId,
                                                        AccountType.DUE_FROM_MERCHANT))));

        List<Line> fboLines = new ArrayList<>();
        addPair(fboLines, Account.fboCash(), Account.pspClearing(line.psp()), line.net());
        addPair(fboLines, Account.operatingCash(), Account.fboCash(), margin);
        if (fboLines.isEmpty()) {
            throw new SettlementRejectedException(line.lineId(), "it moves no money");
        }
        Postings postings = new Postings();
        List<Recorded> results = new ArrayList<>();
        Recorded lineEntry =
                postings.write(
                        new Journal.NewEntry(
                                EntryId.forBusinessKey(line.businessKey()),
                                line.businessKey(),
                                EntryKind.SETTLEMENT,
                                line.payloadHash(),
                                Optional.empty(),
                                Optional.empty(),
                                fboLines),
                        Optional.empty());
        results.add(lineEntry);

        List<MerchantPart> postedParts = new ArrayList<>();
        for (MerchantPart part : parts.values()) {
            List<Line> merchantLines = part.lines();
            if (merchantLines.isEmpty()) {
                continue;
            }
            String merchantKey = BusinessKeys.settlement(line.lineId(), part.merchantId);
            Recorded merchantEntry =
                    postings.write(
                            new Journal.NewEntry(
                                    EntryId.forBusinessKey(merchantKey),
                                    merchantKey,
                                    EntryKind.SETTLEMENT,
                                    part.payloadHash(line, sameBatchReversals),
                                    Optional.empty(),
                                    Optional.empty(),
                                    merchantLines),
                            Optional.empty());
            results.add(merchantEntry);
            if (merchantEntry.outcome() == Recorded.Outcome.POSTED) {
                postedParts.add(part);
            }
        }
        postings.apply();
        // The captures' money moves under the locks taken above, which a refund takes before it
        // reads where the money is. A concurrent line for the same capture waits for those locks,
        // then finds it moved.
        if (lineEntry.outcome() == Recorded.Outcome.POSTED) {
            moves.forEach(
                    (paymentId, location) -> {
                        if (!journal.moveCapture(
                                paymentId, CaptureRecord.Location.UNSETTLED, location)) {
                            throw alreadySettled(line, paymentId);
                        }
                    });
        }
        // The buckets and holds change under the locks on each merchant's maturing and risk
        // reserve balance rows, just taken.
        for (MerchantPart part : postedParts) {
            part.toMaturing.forEach(
                    (maturityDate, amount) ->
                            journal.addToMaturityBucket(part.merchantId, maturityDate, amount));
            if (part.holdback > 0) {
                journal.addToReserveHold(
                        part.merchantId,
                        line.settledOn().plusDays(RESERVE_HELD_FOR_DAYS),
                        part.holdback);
            }
        }
        postings.publish();
        return results;
    }

    /**
     * A capture the line settles must have been captured through the line's PSP, and must not be
     * settled already, unless by this same line.
     */
    private CaptureRecord settleable(
            BatchSettlementLine line, String paymentId, boolean recordedBefore) {
        CaptureRecord capture =
                journal.capture(paymentId)
                        .orElseThrow(
                                () ->
                                        new SettlementRejectedException(
                                                line.lineId(),
                                                "payment " + paymentId + " was never captured"));
        String psp = captured(capture).psp();
        if (!psp.equals(line.psp())) {
            throw new SettlementRejectedException(
                    line.lineId(),
                    "it is from "
                            + line.psp()
                            + ", but payment "
                            + paymentId
                            + " was captured through "
                            + psp);
        }
        if (capture.location() != CaptureRecord.Location.UNSETTLED && !recordedBefore) {
            throw alreadySettled(line, paymentId);
        }
        return capture;
    }

    /**
     * A refund or payer ACH return the line nets must be one the ledger recorded, for the same
     * payment and amount, through the line's PSP: its entry has already moved the money, and the
     * line only nets it.
     *
     * @param item the reversal, as the rejection names it
     */
    private void checkNets(
            BatchSettlementLine line,
            String item,
            String businessKey,
            byte[] payloadHash,
            String paymentId) {
        Journal.Recording recording =
                journal.recording(EntryId.forBusinessKey(businessKey))
                        .orElseThrow(
                                () ->
                                        new SettlementRejectedException(
                                                line.lineId(), item + " was never recorded"));
        if (!Arrays.equals(recording.payloadHash(), payloadHash)) {
            throw new SettlementRejectedException(
                    line.lineId(), item + " was recorded for another payment or amount");
        }
        // The reversal's PSP is its payment's capture PSP: the hash check above pins the payment.
        String psp = captured(journal.capture(paymentId).orElseThrow()).psp();
        if (!psp.equals(line.psp())) {
            throw new SettlementRejectedException(
                    line.lineId(),
                    "it is from " + line.psp() + ", but " + item + " went through " + psp);
        }
    }

    private static SettlementRejectedException alreadySettled(
            BatchSettlementLine line, String paymentId) {
        return new SettlementRejectedException(
                line.lineId(), "payment " + paymentId + " is already settled");
    }

    /** What one merchant's captures in a settlement line credit, and to where. */
    private static final class MerchantPart {

        /** A capture the line settles, and whether its maturity date has arrived. */
        private record Settling(CaptureRecord capture, boolean matured) {}

        private final String merchantId;
        private final List<Settling> captures = new ArrayList<>();
        private long unsettled;
        private long repaid;
        private long holdback;
        private long toAvailable;
        private final TreeMap<LocalDate, Long> toMaturing = new TreeMap<>();

        MerchantPart(String merchantId) {
            this.merchantId = merchantId;
        }

        void add(CaptureRecord capture, boolean matured) {
            captures.add(new Settling(capture, matured));
        }

        /**
         * Works out what the captures credit. Each capture's share of unsettled is what it put into
         * the payable, net of the platform fee and of what refunds and payer ACH returns have taken
         * from it, same-batch refunds included. The shares first repay up to {@code owed}, what
         * the merchant owes as due from merchant (ADRs 0006 and 0014), taking from the capture
         * closest to payout first: soonest maturity date, then payment id. Holdback is the reserve
         * percentage of what is left of each share, so never below zero.
         */
        void settle(long owed) {
            List<Settling> soonestFirst =
                    captures.stream()
                            .sorted(
                                    Comparator.comparing((Settling s) -> s.capture().maturityDate())
                                            .thenComparing(s -> s.capture().paymentId()))
                            .toList();
            for (Settling settling : soonestFirst) {
                CaptureRecord capture = settling.capture();
                long share = capture.unsettled();
                unsettled += share;
                long repays = Math.min(owed - repaid, share);
                repaid += repays;
                long left = share - repays;
                long held =
                        capture.reservePercentage()
                                .multiply(BigDecimal.valueOf(left))
                                .movePointLeft(2)
                                .setScale(0, RoundingMode.HALF_UP)
                                .longValueExact();
                holdback += held;
                long rest = left - held;
                if (settling.matured()) {
                    toAvailable += rest;
                } else if (rest > 0) {
                    toMaturing.merge(capture.maturityDate(), rest, Long::sum);
                }
            }
        }

        /**
         * Dr unsettled / Cr due from merchant, risk reserve, maturing and available, with Dr
         * operating cash / Cr FBO cash for what was repaid: none if it all nets to zero.
         */
        List<Line> lines() {
            List<Line> lines = new ArrayList<>();
            if (unsettled <= 0) {
                return lines;
            }
            lines.add(new Line(Account.unsettled(merchantId), Side.DEBIT, unsettled));
            if (repaid > 0) {
                lines.add(
                        new Line(
                                Account.merchant(merchantId, AccountType.DUE_FROM_MERCHANT),
                                Side.CREDIT,
                                repaid));
            }
            if (holdback > 0) {
                lines.add(
                        new Line(
                                Account.merchant(merchantId, AccountType.RISK_RESERVE),
                                Side.CREDIT,
                                holdback));
            }
            long maturing = toMaturing.values().stream().mapToLong(Long::longValue).sum();
            if (maturing > 0) {
                lines.add(
                        new Line(
                                Account.merchant(merchantId, AccountType.MATURING),
                                Side.CREDIT,
                                maturing));
            }
            if (toAvailable > 0) {
                lines.add(
                        new Line(
                                Account.merchant(merchantId, AccountType.AVAILABLE),
                                Side.CREDIT,
                                toAvailable));
            }
            // The repaid money leaves the FBO account: it was the platform's top-up (ADR 0005).
            addPair(lines, Account.operatingCash(), Account.fboCash(), repaid);
            return lines;
        }

        /**
         * The merchant's items in the line: its captures and the same-batch refunds and payer ACH
         * returns on them.
         */
        byte[] payloadHash(BatchSettlementLine line, Map<String, Long> sameBatchReversals) {
            List<Object> fields =
                    new ArrayList<>(
                            List.of("settlement", line.lineId(), merchantId, line.settledOn()));
            List<String> paymentIds =
                    captures.stream().map(s -> s.capture().paymentId()).sorted().toList();
            for (String paymentId : paymentIds) {
                fields.add(paymentId);
                fields.add(sameBatchReversals.getOrDefault(paymentId, 0L));
            }
            return Hashing.payloadHash(fields.toArray());
        }
    }

    /** Adds Dr {@code debit} / Cr {@code credit} for the amount: flipped if negative, none if zero. */
    private static void addPair(List<Line> lines, Account debit, Account credit, long amount) {
        if (amount > 0) {
            lines.add(new Line(debit, Side.DEBIT, amount));
            lines.add(new Line(credit, Side.CREDIT, amount));
        } else if (amount < 0) {
            lines.add(new Line(credit, Side.DEBIT, -amount));
            lines.add(new Line(debit, Side.CREDIT, -amount));
        }
    }

    /** What the capture record's entry posted. */
    private Captured captured(CaptureRecord capture) {
        return Captured.of(journal.entry(capture.captureEntry()).orElseThrow());
    }

    /** What a capture entry posted: the PSP, the captured amount and both fees. */
    private record Captured(String psp, long amount, long platformFee, long pspFee) {

        static Captured of(Entry capture) {
            Line pspClearing =
                    capture.lines().stream()
                            .filter(
                                    l ->
                                            l.account().type() == AccountType.PSP_CLEARING
                                                    && l.side() == Side.DEBIT)
                            .findFirst()
                            .orElseThrow();
            return new Captured(
                    pspClearing.account().owner(),
                    pspClearing.amount(),
                    total(capture, AccountType.PLATFORM_FEE_REVENUE, Side.CREDIT),
                    total(capture, AccountType.PSP_FEE_EXPENSE, Side.DEBIT));
        }

        private static long total(Entry entry, AccountType type, Side side) {
            return entry.lines().stream()
                    .filter(l -> l.account().type() == type && l.side() == side)
                    .mapToLong(Line::amount)
                    .sum();
        }
    }

    /**
     * Runs maturation for {@code date}, which the caller reads from the simulated clock: the ledger
     * never reads the system clock (ADRs 0013 and 0015). Each merchant with maturity buckets due on
     * {@code date} or earlier gets one entry, {@code maturation:<date>:<merchant id>}: Dr maturing /
     * Cr available for all of them. The buckets are emptied and their capture records move to
     * available.
     *
     * <p>Maturation is idempotent per merchant and date: rerunning a date posts nothing, since its
     * buckets are empty. Money that reaches a due bucket after a merchant's entry for the date is
     * posted (a settlement processed late) waits for the run of a later date.
     *
     * <p>Each merchant's buckets are read and emptied under the lock on its maturing balance row,
     * as settlement fills them, so they always sum to the maturing balance. Unlike other postings,
     * the run must lock before it writes, since the amount it posts is read under the lock. It
     * takes every merchant's maturing and available rows in one call, in account-id order, the
     * order every posting locks in, so it can't deadlock with one.
     *
     * @return one result per merchant it found with buckets due: {@link Recorded.Outcome#POSTED},
     *     or {@link Recorded.Outcome#ALREADY_POSTED} if the merchant's entry for the date was
     *     posted before
     */
    public List<Recorded> runMaturation(LocalDate date) {
        List<String> merchantIds = journal.merchantsWithBucketsDueBy(date);
        List<Long> accountIds = new ArrayList<>();
        for (String merchantId : merchantIds) {
            accountIds.add(accountId(Account.merchant(merchantId, AccountType.MATURING)));
            accountIds.add(accountId(Account.merchant(merchantId, AccountType.AVAILABLE)));
        }
        journal.lockBalances(accountIds);
        Postings postings = new Postings();
        List<Recorded> results = new ArrayList<>();
        for (String merchantId : merchantIds) {
            Account maturing = Account.merchant(merchantId, AccountType.MATURING);
            Account available = Account.merchant(merchantId, AccountType.AVAILABLE);
            long due = journal.dueBucketsTotal(merchantId, date);
            if (due == 0) {
                continue; // a concurrent run matured them first
            }
            String businessKey = BusinessKeys.maturation(date, merchantId);
            results.add(
                    postings.write(
                            new Journal.NewEntry(
                                    EntryId.forBusinessKey(businessKey),
                                    businessKey,
                                    EntryKind.MATURATION,
                                    Hashing.payloadHash("maturation", date, merchantId),
                                    Optional.empty(),
                                    Optional.empty(),
                                    List.of(
                                            new Line(maturing, Side.DEBIT, due),
                                            new Line(available, Side.CREDIT, due))),
                            Optional.empty(),
                            () -> journal.matureDueBuckets(merchantId, date)));
        }
        postings.apply();
        postings.publish();
        return results;
    }

    /** How long the reserve a settlement holds back stays in risk reserve, in calendar days. */
    static final int RESERVE_HELD_FOR_DAYS = 30;

    /**
     * Releases risk reserve as of {@code date}, which the caller reads from the simulated clock:
     * the ledger never reads the system clock (ADRs 0013 and 0015). Reserve is released 30
     * calendar days after the settlement that held it back. Each merchant with reserve holds due
     * on {@code date} or earlier gets one entry, {@code reserve-release:<date>:<merchant id>}: Dr
     * risk reserve for all of them / Cr due from merchant for as much as the merchant owes, with
     * Dr operating cash / Cr FBO cash for that amount, and Cr available for the rest (ADR 0006).
     * The holds are emptied.
     *
     * <p>The release is idempotent per merchant and date: rerunning a date posts nothing, since its
     * holds are empty. Reserve that falls due after a merchant's entry for the date is posted (a
     * settlement processed late) waits for the run of a later date.
     *
     * <p>Each merchant's holds are read and emptied under the lock on its risk reserve balance
     * row, as settlement fills them and the waterfall takes from them. As for maturation, the run
     * locks before it writes, since the amounts it posts are read under the locks: FBO cash,
     * operating cash and each merchant's available, risk reserve and due from merchant, in one
     * call, in account-id order.
     *
     * @return one result per merchant it found with holds due: {@link Recorded.Outcome#POSTED}, or
     *     {@link Recorded.Outcome#ALREADY_POSTED} if the merchant's entry for the date was posted
     *     before
     */
    public List<Recorded> releaseRiskReserve(LocalDate date) {
        List<String> merchantIds = journal.merchantsWithReserveDueBy(date);
        Set<Long> locks = new TreeSet<>();
        if (!merchantIds.isEmpty()) {
            locks.add(accountId(Account.fboCash()));
            locks.add(accountId(Account.operatingCash()));
        }
        for (String merchantId : merchantIds) {
            for (AccountType type : RELEASE_LOCKS) {
                locks.add(accountId(Account.merchant(merchantId, type)));
            }
        }
        journal.lockBalances(locks);
        Postings postings = new Postings();
        List<Recorded> results = new ArrayList<>();
        for (String merchantId : merchantIds) {
            long due = journal.dueReserveTotal(merchantId, date);
            if (due == 0) {
                continue; // a concurrent run released them first
            }
            Account dueFromMerchant = Account.merchant(merchantId, AccountType.DUE_FROM_MERCHANT);
            long repaid = Math.min(due, posted(dueFromMerchant));
            List<Line> lines = new ArrayList<>();
            lines.add(
                    new Line(
                            Account.merchant(merchantId, AccountType.RISK_RESERVE),
                            Side.DEBIT,
                            due));
            if (repaid > 0) {
                lines.add(new Line(dueFromMerchant, Side.CREDIT, repaid));
            }
            if (due > repaid) {
                lines.add(
                        new Line(
                                Account.merchant(merchantId, AccountType.AVAILABLE),
                                Side.CREDIT,
                                due - repaid));
            }
            // The repaid money leaves the FBO account: it was the platform's top-up (ADR 0005).
            addPair(lines, Account.operatingCash(), Account.fboCash(), repaid);
            String businessKey = BusinessKeys.reserveRelease(date, merchantId);
            results.add(
                    postings.write(
                            new Journal.NewEntry(
                                    EntryId.forBusinessKey(businessKey),
                                    businessKey,
                                    EntryKind.RESERVE_RELEASE,
                                    Hashing.payloadHash("reserve-release", date, merchantId),
                                    Optional.empty(),
                                    Optional.empty(),
                                    lines),
                            Optional.empty(),
                            () -> journal.releaseDueReserve(merchantId, date)));
        }
        postings.apply();
        postings.publish();
        return results;
    }

    /**
     * Records a refund the PSP confirmed, full or partial: {@code refund:<refund id>}, Dr the
     * merchant payable account where the payment's money is / Cr PSP clearing (design doc section
     * 4). Before settlement that is unsettled; while the payment is maturing it is maturing, and
     * the refund takes from that payment's maturity bucket (ADR 0014); after maturation it is
     * available. Before settlement it takes only the payment's own share of unsettled, which
     * settlement debits capture by capture. Both fees stay. A payment may have several refunds, each its own entry.
     *
     * <p>A refund is never refused for lack of funds (ADR 0006). What that first account (or
     * bucket) can't cover runs the <b>waterfall</b>: available, then maturing (soonest-maturing
     * bucket first), then unsettled (other captures' shares, oldest capture first), then risk
     * reserve (soonest release date first). Any remainder is Dr due from merchant, and
     * the same entry tops up the FBO account for it: Dr FBO cash / Cr operating cash. Every
     * merchant payable account stays non-negative.
     *
     * <p>Settlement and maturation move a capture's money only while they hold the locks on the
     * merchant's balance rows, so the refund takes every lock it may need before it reads where the
     * money is and how much each account holds: PSP clearing, FBO cash, operating cash and the
     * merchant's unsettled, maturing, available, risk reserve and due from merchant, in one call,
     * in account-id order. Unlike other postings, it locks before it writes, and so holds the hot
     * rows a little longer. A replay finds the entry already posted before it takes any lock.
     *
     * @throws RefundRejectedException if the payment was never captured; nothing is posted
     */
    public Recorded recordRefund(Refund refund) {
        return recordReversal(
                refund.paymentId(),
                refund.amount(),
                refund.businessKey(),
                EntryKind.REFUND,
                refund.payloadHash(),
                () ->
                        new RefundRejectedException(
                                refund.refundId(),
                                "payment " + refund.paymentId() + " was never captured"));
    }

    /**
     * Records a payer's ACH return of a captured ACH payment: {@code payment:<id>:ach-return},
     * posted exactly as a refund of the same amount would be (see {@link #recordRefund}),
     * waterfall, due from merchant and top-up included. Both fees stay. ACH returns can't be
     * refused, so neither is this for lack of funds (ADR 0006).
     *
     * @throws PayerAchReturnRejectedException if the payment was never captured; nothing is posted
     */
    public Recorded recordPayerAchReturn(PayerAchReturn achReturn) {
        return recordReversal(
                achReturn.paymentId(),
                achReturn.amount(),
                achReturn.businessKey(),
                EntryKind.PAYER_ACH_RETURN,
                achReturn.payloadHash(),
                () ->
                        new PayerAchReturnRejectedException(
                                achReturn.paymentId(), "the payment was never captured"));
    }

    /**
     * A merchant's balance rows a settlement line locks before it reads the merchant's capture
     * records and what it owes: the accounts its entry posts to, due from merchant among them, and
     * those a refund locks before it reads where a payment's money is.
     */
    private static final List<AccountType> SETTLEMENT_LOCKS =
            List.of(
                    AccountType.UNSETTLED,
                    AccountType.MATURING,
                    AccountType.AVAILABLE,
                    AccountType.RISK_RESERVE,
                    AccountType.DUE_FROM_MERCHANT);

    /** A merchant's balance rows a release run locks before it reads what is due. */
    private static final List<AccountType> RELEASE_LOCKS =
            List.of(
                    AccountType.AVAILABLE,
                    AccountType.RISK_RESERVE,
                    AccountType.DUE_FROM_MERCHANT);

    /** The waterfall's order after the first account (ADRs 0006 and 0014). */
    private static final List<AccountType> WATERFALL =
            List.of(
                    AccountType.AVAILABLE,
                    AccountType.MATURING,
                    AccountType.UNSETTLED,
                    AccountType.RISK_RESERVE);

    /**
     * A refund or payer ACH return: Dr where the payment's money is, then the waterfall, then due
     * from merchant with its top-up / Cr PSP clearing.
     */
    private Recorded recordReversal(
            String paymentId,
            long amount,
            String businessKey,
            EntryKind kind,
            byte[] payloadHash,
            Supplier<? extends LedgerException> neverCaptured) {
        // A replay takes no lock on the hot FBO cash and operating cash rows. A duplicate that
        // gets past this check waits for the locks, then loses on the entry id.
        EntryId id = EntryId.forBusinessKey(businessKey);
        Optional<Recorded> replayed = alreadyPosted(id, businessKey, payloadHash);
        if (replayed.isPresent()) {
            return replayed.get();
        }
        CaptureRecord found = journal.capture(paymentId).orElseThrow(neverCaptured);
        String merchantId = found.merchantId();
        Account pspClearing = Account.pspClearing(captured(found).psp());
        Account dueFromMerchant = Account.merchant(merchantId, AccountType.DUE_FROM_MERCHANT);
        List<Long> toLock = new ArrayList<>();
        toLock.add(accountId(pspClearing));
        toLock.add(accountId(Account.fboCash()));
        toLock.add(accountId(Account.operatingCash()));
        for (AccountType type : WATERFALL) {
            toLock.add(accountId(Account.merchant(merchantId, type)));
        }
        toLock.add(accountId(dueFromMerchant));
        journal.lockBalances(toLock);
        // Read again under the locks: settlement or maturation may have moved the money meanwhile.
        CaptureRecord capture = journal.capture(paymentId).orElseThrow();
        Waterfall taken = waterfall(capture, amount);

        List<Line> lines = new ArrayList<>();
        taken.fromAccounts()
                .forEach(
                        (type, take) ->
                                lines.add(
                                        new Line(
                                                Account.merchant(merchantId, type),
                                                Side.DEBIT,
                                                take)));
        long due = taken.dueFromMerchant();
        if (due > 0) {
            lines.add(new Line(dueFromMerchant, Side.DEBIT, due));
        }
        lines.add(new Line(pspClearing, Side.CREDIT, amount));
        // The platform covers the shortfall: no merchant is funded by another's money (ADR 0005).
        addPair(lines, Account.fboCash(), Account.operatingCash(), due);
        return record(
                new Journal.NewEntry(
                        id,
                        businessKey,
                        kind,
                        payloadHash,
                        Optional.empty(),
                        Optional.empty(),
                        lines),
                Optional.empty(),
                // Under the locks on maturing, unsettled and risk reserve, taken above.
                () -> {
                    taken.fromBuckets()
                            .forEach(
                                    (date, take) ->
                                            journal.takeFromMaturityBucket(merchantId, date, take));
                    taken.fromCaptures().forEach(journal::takeFromCaptureUnsettled);
                    taken.fromHolds()
                            .forEach(
                                    (date, take) ->
                                            journal.takeFromReserveHold(merchantId, date, take));
                });
    }

    /**
     * What a reversal takes from each merchant payable account, in the order it takes them, from
     * each maturity bucket, from each unsettled capture's share of unsettled and from each reserve
     * hold, by release date; and the remainder, due from merchant.
     */
    private record Waterfall(
            Map<AccountType, Long> fromAccounts,
            Map<LocalDate, Long> fromBuckets,
            Map<String, Long> fromCaptures,
            Map<LocalDate, Long> fromHolds,
            long dueFromMerchant) {}

    /**
     * Works out the waterfall for {@code amount} against the capture's merchant. The caller holds
     * the locks on the merchant's balance rows, under which they and its buckets change.
     */
    private Waterfall waterfall(CaptureRecord capture, long amount) {
        String merchantId = capture.merchantId();
        Map<AccountType, Long> fromAccounts = new LinkedHashMap<>();
        Map<LocalDate, Long> fromBuckets = new LinkedHashMap<>();
        Map<String, Long> fromCaptures = new LinkedHashMap<>();
        Map<LocalDate, Long> fromHolds = new LinkedHashMap<>();
        long remaining = amount;

        // The payment's own money: its maturity bucket, or its share of unsettled, or available.
        AccountType first = capture.location().accountType();
        long firstTake =
                Math.min(
                        remaining,
                        switch (first) {
                            case MATURING ->
                                    journal.maturityBucket(merchantId, capture.maturityDate());
                            case UNSETTLED -> capture.unsettled();
                            default -> posted(Account.merchant(merchantId, first));
                        });
        if (firstTake > 0) {
            fromAccounts.merge(first, firstTake, Long::sum);
            if (first == AccountType.MATURING) {
                fromBuckets.merge(capture.maturityDate(), firstTake, Long::sum);
            } else if (first == AccountType.UNSETTLED) {
                fromCaptures.merge(capture.paymentId(), firstTake, Long::sum);
            }
            remaining -= firstTake;
        }

        for (AccountType type : WATERFALL) {
            if (remaining == 0) {
                break;
            }
            if (type == AccountType.UNSETTLED) {
                // Other payments' shares of unsettled, oldest capture first: settlement debits
                // each capture's share, so what the waterfall takes comes off a capture's.
                for (CaptureRecord other : journal.unsettledCaptures(merchantId)) {
                    long left =
                            other.unsettled() - fromCaptures.getOrDefault(other.paymentId(), 0L);
                    long take = Math.min(remaining, left);
                    if (take > 0) {
                        fromCaptures.merge(other.paymentId(), take, Long::sum);
                        fromAccounts.merge(type, take, Long::sum);
                        remaining -= take;
                    }
                }
                continue;
            }
            long holds =
                    posted(Account.merchant(merchantId, type)) - fromAccounts.getOrDefault(type, 0L);
            long take = Math.min(remaining, holds);
            if (take <= 0) {
                continue;
            }
            fromAccounts.merge(type, take, Long::sum);
            remaining -= take;
            if (type == AccountType.MATURING) {
                // Not tied to a payment's bucket: soonest-maturing first (ADR 0014).
                long fromMaturing = take;
                for (MaturityBucket bucket : journal.maturityBuckets(merchantId)) {
                    long left =
                            bucket.amount()
                                    - fromBuckets.getOrDefault(bucket.maturityDate(), 0L);
                    long fromBucket = Math.min(fromMaturing, left);
                    if (fromBucket > 0) {
                        fromBuckets.merge(bucket.maturityDate(), fromBucket, Long::sum);
                        fromMaturing -= fromBucket;
                    }
                }
            } else if (type == AccountType.RISK_RESERVE) {
                // Soonest release date first: the reserve closest to being released goes first.
                long fromReserve = take;
                for (ReserveHold hold : journal.reserveHolds(merchantId)) {
                    long fromHold = Math.min(fromReserve, hold.amount());
                    if (fromHold > 0) {
                        fromHolds.put(hold.releaseDate(), fromHold);
                        fromReserve -= fromHold;
                    }
                }
            }
        }
        return new Waterfall(fromAccounts, fromBuckets, fromCaptures, fromHolds, remaining);
    }

    private long posted(Account account) {
        return journal.balance(account, false).orElseThrow().posted();
    }

    /** The merchant's maturity buckets that hold money, soonest maturity date first. */
    public List<MaturityBucket> maturityBuckets(String merchantId) {
        return journal.maturityBuckets(merchantId);
    }

    /** The merchant's reserve holds that hold money, soonest release date first. */
    public List<ReserveHold> reserveHolds(String merchantId) {
        return journal.reserveHolds(merchantId);
    }

    /** The payment's capture record, if the payment has been captured. */
    public Optional<CaptureRecord> capture(String paymentId) {
        return journal.capture(paymentId);
    }

    /** The account's posted and pending balance. */
    public Balance balance(Account account) {
        return journal.balance(account, false).orElseThrow(() -> new AccountNotFoundException(account));
    }

    /**
     * The account's balance, read under a row lock on its balance row that holds until the caller's
     * transaction ends. A payout reads available this way before taking it.
     */
    public Balance balanceForUpdate(Account account) {
        return journal.balance(account, true).orElseThrow(() -> new AccountNotFoundException(account));
    }

    /** The entry with this id, with its lines, kind, sequence value and the pending entry it closed. */
    public Optional<Entry> entry(EntryId id) {
        return journal.entry(id);
    }

    private Recorded record(Journal.NewEntry entry, Optional<Entry> closesPending) {
        return record(entry, closesPending, () -> {});
    }

    /** Writes one entry and applies its balance changes: see {@link Postings}. */
    private Recorded record(
            Journal.NewEntry entry, Optional<Entry> closesPending, Runnable alsoWrite) {
        Postings postings = new Postings();
        Recorded recorded = postings.write(entry, closesPending, alsoWrite);
        postings.apply();
        postings.publish();
        return recorded;
    }

    /**
     * The entries one call writes, and the balance changes they add up to. Each entry is written
     * with its lines and anything else its event records; then {@link #apply} locks every balance
     * row the entries change, once, and updates them.
     */
    private final class Postings {

        private final Map<Long, Journal.BalanceChange> changes = new TreeMap<>();
        private final List<Entry> writtenEntries = new ArrayList<>();

        Recorded write(Journal.NewEntry entry, Optional<Entry> closesPending) {
            return write(entry, closesPending, () -> {});
        }

        /**
         * Writes the entry, its lines and anything else the event records ({@code alsoWrite}), and
         * notes its balance changes; or finds the entry already recorded, or its pending entry
         * already closed, and writes nothing.
         */
        Recorded write(Journal.NewEntry entry, Optional<Entry> closesPending, Runnable alsoWrite) {
            List<Journal.NewLine> lines = new ArrayList<>();
            for (Line line : entry.lines()) {
                lines.add(new Journal.NewLine(accountId(line.account()), line));
            }
            if (!journal.insert(entry)) {
                return notInserted(entry);
            }
            journal.insertLines(entry.id(), lines);
            alsoWrite.run();
            addPostingChanges(entry.kind(), lines, changes);
            closesPending.ifPresent(pending -> addClosingChanges(pending, changes));
            Entry written = journal.entry(entry.id()).orElseThrow();
            writtenEntries.add(written);
            return new Recorded(Recorded.Outcome.POSTED, written);
        }

        /**
         * Locks the balance rows last, in account-id order, so two postings can never wait on each
         * other's rows and the locks are held as briefly as the transaction allows (ADR 0004).
         */
        void apply() {
            journal.lockBalances(changes.keySet());
            changes.forEach(journal::change);
        }

        /**
         * Appends one {@code ledger.entries} event for each entry written, none for one found
         * already recorded or whose pending entry was already closed. It must be the recording's
         * last write (ADR 0009): the outbox locks each merchant's event counter until commit.
         */
        void publish() {
            outbox.append(writtenEntries.stream().map(EntryEvents::of).toList());
        }
    }

    private long accountId(Account account) {
        return journal.accountId(account).orElseThrow(() -> new AccountNotFoundException(account));
    }

    private Recorded notInserted(Journal.NewEntry entry) {
        return alreadyPosted(entry.id(), entry.businessKey(), entry.payloadHash())
                .orElseGet(
                        () -> {
                            // No entry with this id: the insert lost on UNIQUE (pending_entry_id),
                            // because another entry closed the pending entry first.
                            EntryId pending = entry.closesPendingEntry().orElseThrow();
                            return new Recorded(
                                    Recorded.Outcome.PENDING_ENTRY_ALREADY_CLOSED,
                                    journal.closingEntry(pending).orElseThrow());
                        });
    }

    /**
     * The entry with this id, as {@link Recorded.Outcome#ALREADY_POSTED}, if the journal holds it;
     * empty if it doesn't.
     *
     * @throws EntryConflictException if it holds it for another business key or payload
     */
    private Optional<Recorded> alreadyPosted(EntryId id, String businessKey, byte[] payloadHash) {
        return journal.recording(id)
                .map(
                        existing -> {
                            if (!existing.sameAs(businessKey, payloadHash)) {
                                throw new EntryConflictException(businessKey);
                            }
                            return new Recorded(
                                    Recorded.Outcome.ALREADY_POSTED,
                                    journal.entry(id).orElseThrow());
                        });
    }

    /**
     * How an entry's own lines change balance rows: a pending entry's add to pending totals, a
     * posted entry's to posted totals, and a void's, which repeat its pending entry's, to nothing.
     * Pending legs on a hot account skip its balance row: it carries posted totals only.
     */
    private static void addPostingChanges(
            EntryKind kind, List<Journal.NewLine> lines, Map<Long, Journal.BalanceChange> changes) {
        for (Journal.NewLine line : lines) {
            long amount = line.line().amount();
            Side side = line.line().side();
            Journal.BalanceChange change =
                    switch (kind) {
                        case AUTHORIZATION ->
                                line.line().account().type().hot()
                                        ? null
                                        : Journal.BalanceChange.pending(side, amount);
                        case CAPTURE,
                                        SETTLEMENT,
                                        MATURATION,
                                        REFUND,
                                        PAYER_ACH_RETURN,
                                        RESERVE_RELEASE ->
                                Journal.BalanceChange.posted(side, amount);
                        case VOID -> null;
                    };
            if (change != null) {
                changes.merge(line.accountId(), change, Journal.BalanceChange::plus);
            }
        }
    }

    /**
     * Closing a pending entry takes its whole hold out of pending totals, whatever the closing
     * entry posts: a partial capture's remainder lapses.
     */
    private void addClosingChanges(Entry pending, Map<Long, Journal.BalanceChange> changes) {
        for (Line line : pending.lines()) {
            if (line.account().type().hot()) {
                continue;
            }
            changes.merge(
                    accountId(line.account()),
                    Journal.BalanceChange.pending(line.side(), -line.amount()),
                    Journal.BalanceChange::plus);
        }
    }
}
