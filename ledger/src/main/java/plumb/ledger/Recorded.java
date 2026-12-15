package plumb.ledger;

/** What recording a business event did, and the entry that records it. */
public record Recorded(Outcome outcome, Entry entry) {

    public enum Outcome {
        /** The entry was written in the caller's transaction. */
        POSTED,
        /**
         * The same event was recorded before: this is the entry it wrote, and nothing changed. A
         * replayed late capture reports this too; its entry closed no pending entry.
         */
        ALREADY_POSTED,
        /**
         * The event would have closed a pending entry that another entry has already closed, e.g. a
         * capture that lost its race with the expiry job (ADR 0004). Nothing was written; the entry
         * is the one that closed it. A normal outcome, not an error: a capture the PSP confirmed is
         * then recorded again, and posts as a late capture.
         */
        PENDING_ENTRY_ALREADY_CLOSED,
        /**
         * A card capture was written with no pending entry to close, because its authorization's
         * pending entry had already been voided or had expired. The PSP, not the ledger, decides
         * expiry, so the money it moved is still recorded; reconciliation raises the break.
         */
        POSTED_AS_LATE_CAPTURE
    }
}
