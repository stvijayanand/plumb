package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Expiring pending entries as of an instant the caller gives (ADRs 0004, 0013 and 0015): a void
 * entry for each open pending entry whose {@code expires_at} has passed.
 *
 * <p>Tests share one database, and expiry looks at every open pending entry, so these
 * authorizations expire years before any other test's (which expire in December 2026), and each
 * test looks only at the results for its own payments. Each test starts by expiring every hold
 * an earlier one left open, so PSP clearing's pending figure moves only by its own.
 */
class ExpiryTest extends LedgerTestBase {

    /** The test's grace period, from {@link LedgerTestBase}. */
    static final Duration GRACE_PERIOD = Duration.ofMinutes(30);

    static final Instant PSP_EXPIRY = Instant.parse("2001-01-01T00:00:00Z");
    static final Instant EXPIRES_AT = PSP_EXPIRY.plus(GRACE_PERIOD);

    /** After every authorization this class and {@link LateCaptureTest} make; before any other's. */
    static final Instant AFTER_EVERY_EARLIER_TEST = Instant.parse("2010-01-01T00:00:00Z");

    String merchantId;
    final Map<String, Entry> authorizations = new HashMap<>();

    @BeforeEach
    void aMerchant() {
        expireEveryEarlierTestsHolds(this);
        merchantId = openMerchant();
    }

    static void expireEveryEarlierTestsHolds(LedgerTestBase test) {
        test.inTransaction(() -> test.ledger.expirePendingEntries(AFTER_EVERY_EARLIER_TEST));
    }

    @Test
    void expiryVoidsOnlyThePendingEntriesThatExpiredBeforeTheGivenInstant() {
        String lapsed = authorized(PSP_EXPIRY);
        Entry lapsedAuthorization = authorizations.get(lapsed);
        String expiresNow = authorized(PSP_EXPIRY.plusSeconds(60));
        String later = authorized(PSP_EXPIRY.plusSeconds(3_600));

        List<Recorded> results =
                inTransaction(() -> ledger.expirePendingEntries(EXPIRES_AT.plusSeconds(60)));

        assertThat(mine(results, lapsed))
                .singleElement()
                .satisfies(
                        r -> {
                            assertThat(r.outcome()).isEqualTo(Recorded.Outcome.POSTED);
                            assertThat(r.entry().kind()).isEqualTo(EntryKind.VOID);
                            assertThat(r.entry().businessKey())
                                    .isEqualTo("payment:" + lapsed + ":expiry");
                            assertThat(r.entry().closedPendingEntry())
                                    .contains(lapsedAuthorization.id());
                        });
        assertThat(mine(results, expiresNow)).as("expires at the instant itself").isEmpty();
        assertThat(mine(results, later)).isEmpty();
        // Two holds of 1,000 are still open.
        assertThat(unsettled().pending()).isEqualTo(200_000);
        assertThat(unsettled().posted()).isZero();
    }

    @Test
    void rerunningExpiryPostsNothingNew() {
        String lapsed = authorized(PSP_EXPIRY);
        Instant asOf = EXPIRES_AT.plusSeconds(1);
        inTransaction(() -> ledger.expirePendingEntries(asOf));
        Balance pspClearing = inTransaction(() -> ledger.balance(Account.pspClearing("psp-a")));

        List<Recorded> rerun = inTransaction(() -> ledger.expirePendingEntries(asOf));
        List<Recorded> later =
                inTransaction(() -> ledger.expirePendingEntries(asOf.plus(Duration.ofDays(1))));

        assertThat(mine(rerun, lapsed)).isEmpty();
        assertThat(mine(later, lapsed)).isEmpty();
        assertThat(unsettled().pending()).isZero();
        assertThat(inTransaction(() -> ledger.balance(Account.pspClearing("psp-a"))))
                .isEqualTo(pspClearing);
    }

    @Test
    void expiryTakesTheHoldOutOfPendingTotalsAndPostsNothing() {
        authorized(PSP_EXPIRY);
        Balance pspClearing = inTransaction(() -> ledger.balance(Account.pspClearing("psp-a")));

        inTransaction(() -> ledger.expirePendingEntries(EXPIRES_AT.plusSeconds(1)));

        Balance after = inTransaction(() -> ledger.balance(Account.pspClearing("psp-a")));
        assertThat(after.pending()).isEqualTo(pspClearing.pending() - 100_000);
        assertThat(after.posted()).isEqualTo(pspClearing.posted());
        assertThat(unsettled().pending()).isZero();
        assertThat(unsettled().posted()).isZero();
    }

    @Test
    void aVoidAfterExpiryFindsThePendingEntryAlreadyClosed() {
        String paymentId = authorized(PSP_EXPIRY);
        Recorded expiry =
                mine(inTransaction(() -> ledger.expirePendingEntries(EXPIRES_AT.plusSeconds(1))), paymentId)
                        .getFirst();

        Recorded voided = inTransaction(() -> ledger.recordVoid(paymentId));

        assertThat(voided.outcome()).isEqualTo(Recorded.Outcome.PENDING_ENTRY_ALREADY_CLOSED);
        assertThat(voided.entry()).as("the entry that closed it").isEqualTo(expiry.entry());
        assertThat(unsettled().pending()).isZero();
    }

    String authorized(Instant pspAuthorizationExpiresAt) {
        String paymentId = newPaymentId();
        Entry authorization =
                inTransaction(
                                () ->
                                        ledger.recordAuthorization(
                                                new Authorization(
                                                        paymentId,
                                                        merchantId,
                                                        "psp-a",
                                                        100_000,
                                                        pspAuthorizationExpiresAt)))
                        .entry();
        authorizations.put(paymentId, authorization);
        return paymentId;
    }

    Balance unsettled() {
        return inTransaction(() -> ledger.balance(Account.unsettled(merchantId)));
    }

    static List<Recorded> mine(List<Recorded> results, String paymentId) {
        return results.stream()
                .filter(r -> r.entry().businessKey().contains(paymentId))
                .toList();
    }
}
