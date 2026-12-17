package plumb.ledger;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import plumb.outbox.NewEvent;

/**
 * The {@code ledger.entries} events the ledger writes to the outbox (ADR 0009): one per entry it
 * writes, whichever module records it, and none for a call that writes no entry.
 *
 * <p>An event is keyed by its entry's merchant, or {@value Account#PLATFORM} for an entry that
 * touches no merchant account (a settlement line's own entry). The aggregate is that merchant's
 * ledger, so {@code aggregate_version} counts the merchant's entries. Its {@code event_id} is the
 * entry id, and it carries the entry with its lines.
 */
final class EntryEvents {

    static final String TOPIC = "ledger.entries";
    static final String TYPE = "ledger.entry_recorded";
    static final int SCHEMA_VERSION = 1;
    static final String AGGREGATE_TYPE = "ledger";

    private EntryEvents() {}

    static NewEvent of(Entry entry) {
        return new NewEvent(
                entry.id().value(),
                TOPIC,
                TYPE,
                SCHEMA_VERSION,
                AGGREGATE_TYPE,
                key(entry),
                Payload.of(entry));
    }

    /**
     * The entry's merchant, or the platform if it touches no merchant account. Every entry the
     * ledger writes touches one merchant's accounts at most.
     */
    static String key(Entry entry) {
        List<String> merchants =
                entry.lines().stream()
                        .map(Line::account)
                        .filter(a -> a.type().owner() == AccountType.Owner.MERCHANT)
                        .map(Account::owner)
                        .distinct()
                        .toList();
        if (merchants.size() > 1) {
            throw new IllegalStateException(
                    "entry " + entry.businessKey() + " touches several merchants: " + merchants);
        }
        return merchants.isEmpty() ? Account.PLATFORM : merchants.getFirst();
    }

    /** The event's payload, version 1: the entry as written, with its lines in order. */
    record Payload(
            UUID entryId,
            String businessKey,
            EntryKind kind,
            long sequence,
            UUID closedPendingEntry,
            Instant expiresAt,
            List<PayloadLine> lines) {

        static Payload of(Entry entry) {
            return new Payload(
                    entry.id().value(),
                    entry.businessKey(),
                    entry.kind(),
                    entry.sequence(),
                    entry.closedPendingEntry().map(EntryId::value).orElse(null),
                    entry.expiresAt().orElse(null),
                    entry.lines().stream().map(PayloadLine::of).toList());
        }
    }

    record PayloadLine(AccountType accountType, String accountOwner, Side side, long amount) {

        static PayloadLine of(Line line) {
            return new PayloadLine(
                    line.account().type(), line.account().owner(), line.side(), line.amount());
        }
    }
}
