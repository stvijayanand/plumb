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
                        List.of(debit, credit)));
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
                        pending.lines()));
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

    private Recorded record(Journal.NewEntry entry) {
        List<Journal.NewLine> lines = new ArrayList<>();
        for (Line line : entry.lines()) {
            long accountId =
                    journal.accountId(line.account())
                            .orElseThrow(() -> new AccountNotFoundException(line.account()));
            lines.add(new Journal.NewLine(accountId, line));
        }
        if (!journal.insert(entry)) {
            return alreadyRecorded(entry);
        }
        journal.insertLines(entry.id(), lines);
        // Balance rows are locked as they are updated, so update them in account-id order: two
        // postings can then never wait on each other's rows (ADR 0004).
        balanceChanges(entry.kind(), lines).forEach(journal::change);
        return new Recorded(Recorded.Outcome.POSTED, journal.entry(entry.id()).orElseThrow());
    }

    private Recorded alreadyRecorded(Journal.NewEntry entry) {
        // No entry with this id means the insert lost on UNIQUE (pending_entry_id): another entry
        // closed the pending entry first. Only a void closes one so far, so this can't happen yet;
        // #73 (capture/expiry race) makes it a result the caller handles, not an error.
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
     * How an entry's lines change balance rows, by account id. A pending entry's lines add to
     * pending totals; a void's lines, which repeat its pending entry's, take them away again.
     * Pending legs on a hot account skip its balance row: it carries posted totals only.
     */
    private static Map<Long, Journal.BalanceChange> balanceChanges(
            EntryKind kind, List<Journal.NewLine> lines) {
        Map<Long, Journal.BalanceChange> changes = new TreeMap<>();
        for (Journal.NewLine line : lines) {
            if (line.line().account().type().hot()) {
                continue;
            }
            long sign =
                    switch (kind) {
                        case AUTHORIZATION -> 1;
                        case VOID -> -1;
                    };
            long amount = sign * line.line().amount();
            Journal.BalanceChange change =
                    line.line().side() == Side.DEBIT
                            ? new Journal.BalanceChange(0, 0, amount, 0)
                            : new Journal.BalanceChange(0, 0, 0, amount);
            changes.merge(line.accountId(), change, Journal.BalanceChange::plus);
        }
        return changes;
    }
}
