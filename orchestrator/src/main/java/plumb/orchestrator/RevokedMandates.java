package plumb.orchestrator;

import java.time.Instant;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Revoked mandates (design doc section 6): an unauthorized ACH return code revokes the payer's
 * mandate to the merchant, and a revoked bank account token is rejected for any later attempt or
 * new payment of that merchant. The first revocation stands; another for the same token changes
 * nothing.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class RevokedMandates {

    private final JdbcClient jdbc;

    RevokedMandates(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Revokes the payment's mandate: its merchant's for its token. */
    void revoke(Payments.Payment payment, String returnCode, Instant at) {
        jdbc.sql(
                        """
                        INSERT INTO revoked_mandate (merchant_id, psp_token, payment_id, return_code, revoked_at)
                        VALUES (?, ?, ?, ?, ?)
                        ON CONFLICT (merchant_id, psp_token) DO NOTHING
                        """)
                .params(
                        payment.merchantId(),
                        payment.pspToken(),
                        payment.id(),
                        returnCode,
                        at.atOffset(ZoneOffset.UTC))
                .update();
    }

    /**
     * Whether the payment may not have a debit submitted: an ACH payment whose merchant's mandate
     * for its token is revoked. Checked before each attempt's submit (#103).
     */
    boolean blockSubmit(Payments.Payment payment) {
        return payment.method() == Method.ACH && isRevoked(payment.merchantId(), payment.pspToken());
    }

    /** Whether the merchant's mandate for this token is revoked. */
    boolean isRevoked(String merchantId, String pspToken) {
        return jdbc.sql("SELECT count(*) FROM revoked_mandate WHERE merchant_id = ? AND psp_token = ?")
                        .params(merchantId, pspToken)
                        .query(Long.class)
                        .single()
                > 0;
    }
}
