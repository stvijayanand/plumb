package plumb.ledger;

/** What recording a business event did, and the entry that records it. */
public record Recorded(Outcome outcome, Entry entry) {

    public enum Outcome {
        /** The entry was written in the caller's transaction. */
        POSTED,
        /** The same event was recorded before: this is the entry it wrote, and nothing changed. */
        ALREADY_POSTED
    }
}
