package plumb.ledger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The ledger's public interface (design doc section 5, ADR 0004). Callers record business events;
 * the ledger turns each into a balanced entry. It is the only code that writes ledger entries.
 *
 * <p>Every operation joins the caller's transaction, and fails if there is none. The ledger never
 * commits: the entry commits or rolls back with whatever else the caller wrote.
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
     * totals. Like the authorization, it takes no lock on PSP clearing's balance row.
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
     * Records a card capture: one posted entry with the captured amount and both fees (see {@link
     * Capture}), which closes the payment's authorization pending entry. A partial capture closes
     * it too: the remainder lapses, as with TigerBeetle's partial post, and the whole hold leaves
     * unsettled's pending totals.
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
        return recordCapture(capture, "card", Optional.of(pending));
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
        Line held = debitLine(pending);
        Account heldCredit = creditLine(pending).account();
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

    private static Line debitLine(Entry entry) {
        return entry.lines().stream().filter(l -> l.side() == Side.DEBIT).findFirst().orElseThrow();
    }

    private static Line creditLine(Entry entry) {
        return entry.lines().stream().filter(l -> l.side() == Side.CREDIT).findFirst().orElseThrow();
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

    /**
     * Writes the entry, its lines and anything else the event records ({@code alsoWrite}), then
     * locks and updates the balance rows; or finds the entry already recorded and writes nothing.
     */
    private Recorded record(
            Journal.NewEntry entry, Optional<Entry> closesPending, Runnable alsoWrite) {
        List<Journal.NewLine> lines = new ArrayList<>();
        for (Line line : entry.lines()) {
            lines.add(new Journal.NewLine(accountId(line.account()), line));
        }
        if (!journal.insert(entry)) {
            return alreadyRecorded(entry);
        }
        journal.insertLines(entry.id(), lines);
        alsoWrite.run();
        Map<Long, Journal.BalanceChange> changes = new TreeMap<>();
        addPostingChanges(entry.kind(), lines, changes);
        closesPending.ifPresent(pending -> addClosingChanges(pending, changes));
        // Lock the balance rows last, in account-id order, so two postings can never wait on each
        // other's rows and the locks are held as briefly as the transaction allows (ADR 0004).
        journal.lockBalances(changes.keySet());
        changes.forEach(journal::change);
        return new Recorded(Recorded.Outcome.POSTED, journal.entry(entry.id()).orElseThrow());
    }

    private long accountId(Account account) {
        return journal.accountId(account).orElseThrow(() -> new AccountNotFoundException(account));
    }

    private Recorded alreadyRecorded(Journal.NewEntry entry) {
        // No entry with this id means the insert lost on UNIQUE (pending_entry_id): another entry
        // closed the pending entry first, e.g. a capture arriving after its authorization's void.
        // #73 (capture/expiry race, late captures) makes this a result the caller handles.
        Journal.Recording existing =
                journal.recording(entry.id())
                        .orElseThrow(
                                () ->
                                        new IllegalStateException(
                                                "Pending entry "
                                                        + entry.closesPendingEntry().orElseThrow()
                                                        + " is already closed"));
        if (!existing.sameAs(entry)) {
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
            boolean debit = line.line().side() == Side.DEBIT;
            Journal.BalanceChange change =
                    switch (kind) {
                        case AUTHORIZATION ->
                                line.line().account().type().hot()
                                        ? null
                                        : debit
                                                ? new Journal.BalanceChange(0, 0, amount, 0)
                                                : new Journal.BalanceChange(0, 0, 0, amount);
                        case CAPTURE ->
                                debit
                                        ? new Journal.BalanceChange(amount, 0, 0, 0)
                                        : new Journal.BalanceChange(0, amount, 0, 0);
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
            long amount = -line.amount();
            Journal.BalanceChange change =
                    line.side() == Side.DEBIT
                            ? new Journal.BalanceChange(0, 0, amount, 0)
                            : new Journal.BalanceChange(0, 0, 0, amount);
            changes.merge(accountId(line.account()), change, Journal.BalanceChange::plus);
        }
    }
}
