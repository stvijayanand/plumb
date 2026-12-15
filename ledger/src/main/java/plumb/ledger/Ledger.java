package plumb.ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Supplier;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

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
 * <p>Recording an event the journal already holds returns the existing entry as {@link
 * Recorded.Outcome#ALREADY_POSTED}; the same entry id with a different payload is an {@link
 * EntryConflictException}. All amounts are integer cents.
 */
@Transactional(propagation = Propagation.MANDATORY)
public class Ledger {

    private final Journal journal;
    private final LedgerProperties properties;

    Ledger(Journal journal, LedgerProperties properties) {
        this.journal = journal;
        this.properties = properties;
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
                        CaptureRecord.Location.UNSETTLED);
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
     * Records a PSP settlement line that covers a single capture (design doc section 4, ADR 0014):
     *
     * <ul>
     *   <li>the line's entry, {@code settlement:<line id>}: Dr FBO cash / Cr PSP clearing for the
     *       line's net, and the margin sweep, Dr operating cash / Cr FBO cash for the platform fee
     *       minus the PSP fee (flipped if the PSP fee is the larger)
     *   <li>the merchant's entry, {@code settlement:<line id>:<merchant id>}: Dr unsettled for the
     *       merchant's net (the captured amount less the platform fee); Cr risk reserve for the
     *       holdback, the capture's reserve percentage of that net, rounded half up to the cent; Cr
     *       maturing with the rest, in the maturity bucket for the capture's maturity date. A
     *       capture whose maturity date has arrived by the day the line settled is credited straight
     *       to available instead.
     * </ul>
     *
     * The capture record's location moves to maturing or available. Replaying the line posts
     * nothing new and returns the entries already posted.
     *
     * @return the line's entry, then the merchant's, if the merchant's net is more than zero
     * @throws SettlementRejectedException if the payment was never captured, was captured through
     *     another PSP or is already settled by another line, or the line's net isn't the capture's
     *     amount less its PSP fee. When another line settles the same capture concurrently, this
     *     is thrown after the line's entry is written, so the caller's transaction must roll back
     *     (as Spring's does on any runtime exception) for nothing to post
     */
    public List<Recorded> recordSettlementLine(SettlementLine line) {
        CaptureRecord capture =
                journal.capture(line.paymentId())
                        .orElseThrow(
                                () ->
                                        new SettlementRejectedException(
                                                line.lineId(),
                                                "payment " + line.paymentId() + " was never captured"));
        Captured captured = captured(capture);
        checkSettles(line, capture, captured);

        long merchantNet = captured.amount() - captured.platformFee();
        long holdback =
                capture.reservePercentage()
                        .multiply(BigDecimal.valueOf(merchantNet))
                        .movePointLeft(2)
                        .setScale(0, RoundingMode.HALF_UP)
                        .longValueExact();
        long toMaturingOrAvailable = merchantNet - holdback;
        boolean matured = !capture.maturityDate().isAfter(line.settledOn());
        CaptureRecord.Location location =
                matured ? CaptureRecord.Location.AVAILABLE : CaptureRecord.Location.MATURING;

        List<Line> fboLines = new ArrayList<>();
        addPair(fboLines, Account.fboCash(), Account.pspClearing(line.psp()), line.net());
        addPair(
                fboLines,
                Account.operatingCash(),
                Account.fboCash(),
                captured.platformFee() - captured.pspFee());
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

        Optional<Recorded> merchantEntry = Optional.empty();
        if (merchantNet > 0) {
            String merchantKey = BusinessKeys.settlement(line.lineId(), capture.merchantId());
            List<Line> merchantLines = new ArrayList<>();
            merchantLines.add(new Line(Account.unsettled(capture.merchantId()), Side.DEBIT, merchantNet));
            if (holdback > 0) {
                merchantLines.add(
                        new Line(
                                Account.merchant(capture.merchantId(), AccountType.RISK_RESERVE),
                                Side.CREDIT,
                                holdback));
            }
            if (toMaturingOrAvailable > 0) {
                merchantLines.add(
                        new Line(
                                Account.merchant(
                                        capture.merchantId(),
                                        matured ? AccountType.AVAILABLE : AccountType.MATURING),
                                Side.CREDIT,
                                toMaturingOrAvailable));
            }
            merchantEntry =
                    Optional.of(
                            postings.write(
                                    new Journal.NewEntry(
                                            EntryId.forBusinessKey(merchantKey),
                                            merchantKey,
                                            EntryKind.SETTLEMENT,
                                            Hashing.payloadHash(
                                                    "settlement",
                                                    line.lineId(),
                                                    capture.merchantId(),
                                                    line.paymentId(),
                                                    line.settledOn()),
                                            Optional.empty(),
                                            Optional.empty(),
                                            merchantLines),
                                    Optional.empty()));
            results.add(merchantEntry.get());
        }
        postings.apply();
        // The capture's money moves under the locks on the balance rows just taken, which a refund
        // takes before it reads where the money is. A concurrent line for the same capture waits
        // for those locks, then finds it moved.
        if (lineEntry.outcome() == Recorded.Outcome.POSTED
                && !journal.moveCapture(
                        line.paymentId(), CaptureRecord.Location.UNSETTLED, location)) {
            throw alreadySettled(line);
        }
        // The buckets change under the lock on the merchant's maturing balance row, just taken.
        if (!matured
                && toMaturingOrAvailable > 0
                && merchantEntry.map(r -> r.outcome() == Recorded.Outcome.POSTED).orElse(false)) {
            journal.addToMaturityBucket(
                    capture.merchantId(), capture.maturityDate(), toMaturingOrAvailable);
        }
        return results;
    }

    /**
     * A settlement line must be the PSP's settlement of this capture, for the capture's amount less
     * its PSP fee, and the capture must not be settled already, unless by this same line.
     */
    private void checkSettles(SettlementLine line, CaptureRecord capture, Captured captured) {
        if (!captured.psp().equals(line.psp())) {
            throw new SettlementRejectedException(
                    line.lineId(),
                    "it is from " + line.psp() + ", but the capture was through " + captured.psp());
        }
        long net = captured.amount() - captured.pspFee();
        if (line.net() != net) {
            throw new SettlementRejectedException(
                    line.lineId(),
                    "its net is "
                            + line.net()
                            + ", but the capture's amount less its PSP fee is "
                            + net);
        }
        if (capture.location() != CaptureRecord.Location.UNSETTLED
                && journal.recording(EntryId.forBusinessKey(line.businessKey())).isEmpty()) {
            throw alreadySettled(line);
        }
    }

    private static SettlementRejectedException alreadySettled(SettlementLine line) {
        return new SettlementRejectedException(
                line.lineId(), "payment " + line.paymentId() + " is already settled");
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
        return results;
    }

    /**
     * Records a refund the PSP confirmed, full or partial: {@code refund:<refund id>}, Dr the
     * merchant payable account where the payment's money is / Cr PSP clearing (design doc section
     * 4). Before settlement that is unsettled; while the payment is maturing it is maturing, and
     * the refund takes from that payment's maturity bucket (ADR 0014); after maturation it is
     * available. Both fees stay. A payment may have several refunds, each its own entry.
     *
     * <p>A refund is never refused for lack of funds (ADR 0006). What that first account (or
     * bucket) can't cover runs the <b>waterfall</b>: available, then maturing (soonest-maturing
     * bucket first), then unsettled, then risk reserve. Any remainder is Dr due from merchant, and
     * the same entry tops up the FBO account for it: Dr FBO cash / Cr operating cash. Every
     * merchant payable account stays non-negative.
     *
     * <p>Settlement and maturation move a capture's money only while they hold the locks on the
     * merchant's balance rows, so the refund takes every lock it may need before it reads where the
     * money is and how much each account holds: PSP clearing, FBO cash, operating cash and the
     * merchant's unsettled, maturing, available, risk reserve and due from merchant, in one call,
     * in account-id order. Unlike other postings, it locks before it writes, and so holds the hot
     * rows a little longer.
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
                        EntryId.forBusinessKey(businessKey),
                        businessKey,
                        kind,
                        payloadHash,
                        Optional.empty(),
                        Optional.empty(),
                        lines),
                Optional.empty(),
                // Under the lock on maturing, taken above.
                () ->
                        taken.fromBuckets()
                                .forEach(
                                        (date, take) ->
                                                journal.takeFromMaturityBucket(
                                                        merchantId, date, take)));
    }

    /**
     * What a reversal takes from each merchant payable account, in the order it takes them, and
     * from each maturity bucket; and the remainder, due from merchant.
     */
    private record Waterfall(
            Map<AccountType, Long> fromAccounts,
            Map<LocalDate, Long> fromBuckets,
            long dueFromMerchant) {}

    /**
     * Works out the waterfall for {@code amount} against the capture's merchant. The caller holds
     * the locks on the merchant's balance rows, under which they and its buckets change.
     */
    private Waterfall waterfall(CaptureRecord capture, long amount) {
        String merchantId = capture.merchantId();
        Map<AccountType, Long> fromAccounts = new LinkedHashMap<>();
        Map<LocalDate, Long> fromBuckets = new LinkedHashMap<>();
        long remaining = amount;

        AccountType first = capture.location().accountType();
        long firstTake =
                Math.min(
                        remaining,
                        first == AccountType.MATURING
                                ? journal.maturityBucket(merchantId, capture.maturityDate())
                                : posted(Account.merchant(merchantId, first)));
        if (firstTake > 0) {
            fromAccounts.merge(first, firstTake, Long::sum);
            if (first == AccountType.MATURING) {
                fromBuckets.merge(capture.maturityDate(), firstTake, Long::sum);
            }
            remaining -= firstTake;
        }

        for (AccountType type : WATERFALL) {
            if (remaining == 0) {
                break;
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
            }
        }
        return new Waterfall(fromAccounts, fromBuckets, remaining);
    }

    private long posted(Account account) {
        return journal.balance(account, false).orElseThrow().posted();
    }

    /** The merchant's maturity buckets that hold money, soonest maturity date first. */
    public List<MaturityBucket> maturityBuckets(String merchantId) {
        return journal.maturityBuckets(merchantId);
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
        return recorded;
    }

    /**
     * The entries one call writes, and the balance changes they add up to. Each entry is written
     * with its lines and anything else its event records; then {@link #apply} locks every balance
     * row the entries change, once, and updates them.
     */
    private final class Postings {

        private final Map<Long, Journal.BalanceChange> changes = new TreeMap<>();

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
            return new Recorded(Recorded.Outcome.POSTED, journal.entry(entry.id()).orElseThrow());
        }

        /**
         * Locks the balance rows last, in account-id order, so two postings can never wait on each
         * other's rows and the locks are held as briefly as the transaction allows (ADR 0004).
         */
        void apply() {
            journal.lockBalances(changes.keySet());
            changes.forEach(journal::change);
        }
    }

    private long accountId(Account account) {
        return journal.accountId(account).orElseThrow(() -> new AccountNotFoundException(account));
    }

    private Recorded notInserted(Journal.NewEntry entry) {
        Optional<Journal.Recording> existing = journal.recording(entry.id());
        if (existing.isEmpty()) {
            // No entry with this id: the insert lost on UNIQUE (pending_entry_id), because another
            // entry closed the pending entry first.
            EntryId pending = entry.closesPendingEntry().orElseThrow();
            return new Recorded(
                    Recorded.Outcome.PENDING_ENTRY_ALREADY_CLOSED,
                    journal.closingEntry(pending).orElseThrow());
        }
        if (!existing.get().sameAs(entry)) {
            throw new EntryConflictException(entry.businessKey());
        }
        return new Recorded(Recorded.Outcome.ALREADY_POSTED, journal.entry(entry.id()).orElseThrow());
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
                        case CAPTURE, SETTLEMENT, MATURATION, REFUND, PAYER_ACH_RETURN ->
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
