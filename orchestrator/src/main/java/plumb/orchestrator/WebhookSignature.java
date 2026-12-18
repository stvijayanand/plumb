package plumb.orchestrator;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * A webhook's {@code Psp-Signature} header: {@code t=<unix seconds>,v1=<hex>}, where {@code v1} is
 * the HMAC-SHA256 of {@code <t>.<body>} under the PSP's secret and {@code t} is the wall-clock time
 * the PSP signed it (psp-simulator/README.md, Webhooks).
 */
final class WebhookSignature {

    private WebhookSignature() {}

    /**
     * Whether {@code header} signs {@code body} with {@code secret}, at a time within {@code
     * tolerance} of {@code now}. A missing or malformed header doesn't verify.
     */
    static boolean verifies(String header, byte[] body, String secret, Instant now, Duration tolerance) {
        if (header == null) {
            return false;
        }
        String t = null;
        String v1 = null;
        for (String part : header.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                t = trimmed.substring(2);
            } else if (trimmed.startsWith("v1=")) {
                v1 = trimmed.substring(3);
            }
        }
        if (t == null || v1 == null) {
            return false;
        }
        long signedAt;
        byte[] given;
        try {
            signedAt = Long.parseLong(t);
            given = HexFormat.of().parseHex(v1);
        } catch (IllegalArgumentException e) {
            return false;
        }
        long age = Math.abs(now.getEpochSecond() - signedAt);
        if (age > tolerance.toSeconds()) {
            return false;
        }
        return MessageDigest.isEqual(hmac(secret, t, body), given);
    }

    private static byte[] hmac(String secret, String t, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((t + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(body);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }
}
