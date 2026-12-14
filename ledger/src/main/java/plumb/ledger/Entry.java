package plumb.ledger;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * A journal entry as written.
 *
 * @param businessKey the readable key the id is a hash of, e.g. {@code payment:<id>:authorization}
 * @param sequence the entry's value from the entry sequence: a total order for audit, not a cursor
 *     (ADR 0004)
 * @param closedPendingEntry the pending entry this entry closed, if it is a closing entry
 * @param expiresAt when a pending entry lapses: the PSP's authorization expiry plus the grace period
 * @param lines in the order they were written
 */
public record Entry(
        EntryId id,
        String businessKey,
        EntryKind kind,
        long sequence,
        Optional<EntryId> closedPendingEntry,
        Optional<Instant> expiresAt,
        List<Line> lines) {

    public Entry {
        lines = List.copyOf(lines);
    }
}
