package plumb.ledger;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The ledger's settings, under {@code plumb.ledger}.
 *
 * @param authorizationGracePeriod added to the PSP's authorization expiry to give a pending entry's
 *     {@code expires_at}, so a capture in flight normally closes the pending entry before the
 *     expiry job does (ADR 0004)
 */
@ConfigurationProperties("plumb.ledger")
public record LedgerProperties(@DefaultValue("1h") Duration authorizationGracePeriod) {

    public LedgerProperties {
        if (authorizationGracePeriod.isNegative()) {
            throw new IllegalArgumentException("authorization-grace-period is negative");
        }
    }
}
