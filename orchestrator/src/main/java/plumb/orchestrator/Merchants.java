package plumb.orchestrator;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import plumb.ledger.CaptureTerms;
import plumb.ledger.Ledger;

/**
 * Merchants, their tiers and their API keys. A key is stored only as its SHA-256 hash, and a
 * merchant-facing request's merchant is the one whose key it carries.
 */
@Component
class Merchants {

    /** A merchant as the admin API shows it: never its key. */
    record Merchant(String merchantId, String tier) {}

    private final JdbcClient jdbc;
    private final Ledger ledger;

    Merchants(JdbcClient jdbc, Ledger ledger) {
        this.jdbc = jdbc;
        this.ledger = ledger;
    }

    /** Whether the tier exists in the tier table. */
    boolean tierExists(String tier) {
        return jdbc.sql("SELECT count(*) FROM merchant_tier WHERE tier = ?")
                        .param(tier)
                        .query(Long.class)
                        .single()
                > 0;
    }

    /**
     * Creates the merchant and opens its ledger accounts, in one transaction. Creating a merchant
     * that exists changes nothing, whatever tier and key are given.
     *
     * @return whether it was created, and the merchant as it stands
     */
    @Transactional
    Created create(String merchantId, String tier, String apiKey) {
        int inserted =
                jdbc.sql(
                                """
                                INSERT INTO merchant (id, tier, api_key_hash) VALUES (?, ?, ?)
                                ON CONFLICT (id) DO NOTHING
                                """)
                        .params(merchantId, tier, hash(apiKey))
                        .update();
        if (inserted == 1) {
            ledger.openMerchantAccounts(merchantId);
        }
        Merchant merchant =
                jdbc.sql("SELECT id, tier FROM merchant WHERE id = ?")
                        .param(merchantId)
                        .query((row, n) -> new Merchant(row.getString("id"), row.getString("tier")))
                        .single();
        return new Created(inserted == 1, merchant);
    }

    record Created(boolean created, Merchant merchant) {}

    /** The merchant whose API key this is, if any. */
    Optional<String> authenticate(String apiKey) {
        return jdbc.sql("SELECT id FROM merchant WHERE api_key_hash = ?")
                .param(hash(apiKey))
                .query(String.class)
                .optional();
    }

    /** The merchant tier's terms as they stand now, which a capture is recorded under. */
    CaptureTerms captureTerms(String merchantId) {
        return jdbc.sql(
                        """
                        SELECT t.delay_after_capture, t.reserve_percentage
                        FROM merchant m JOIN merchant_tier t ON t.tier = m.tier
                        WHERE m.id = ?
                        """)
                .param(merchantId)
                .query(
                        (row, n) ->
                                new CaptureTerms(
                                        row.getInt("delay_after_capture"),
                                        row.getObject("reserve_percentage", BigDecimal.class)))
                .single();
    }

    static byte[] hash(String apiKey) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(apiKey.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
