package plumb.ledger;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/**
 * A ledger entry's id: a deterministic hash of its business key, so the same business event
 * always maps to the same entry (ADR 0004). The first 128 bits of the key's SHA-256, laid out as a
 * version 8 (custom) UUID.
 */
public record EntryId(UUID value) {

    public EntryId {
        Objects.requireNonNull(value, "value");
    }

    static EntryId forBusinessKey(String businessKey) {
        byte[] hash = Hashing.sha256(businessKey.getBytes(StandardCharsets.UTF_8));
        hash[6] = (byte) ((hash[6] & 0x0f) | 0x80); // version 8
        hash[8] = (byte) ((hash[8] & 0x3f) | 0x80); // IETF variant
        ByteBuffer bytes = ByteBuffer.wrap(hash, 0, 16);
        return new EntryId(new UUID(bytes.getLong(), bytes.getLong()));
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
