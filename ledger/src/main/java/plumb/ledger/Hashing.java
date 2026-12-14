package plumb.ledger;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** SHA-256 for entry ids and payload hashes. */
final class Hashing {

    private Hashing() {}

    static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JDK has SHA-256", e);
        }
    }

    /**
     * The hash of an event's payload, its fields in order. Each field is length-prefixed, so no
     * two different lists of fields encode the same way.
     */
    static byte[] payloadHash(Object... fields) {
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        for (Object field : fields) {
            byte[] bytes = String.valueOf(field).getBytes(StandardCharsets.UTF_8);
            encoded.writeBytes((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
            encoded.writeBytes(bytes);
        }
        return sha256(encoded.toByteArray());
    }
}
