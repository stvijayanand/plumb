package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The ledger's invariants, checked against the journal and the balance rows (#80). Tests share one
 * database, so the checks that platform-wide accounts make are deltas over a {@link Snapshot}
 * taken before the test's events: FBO cash and PSP clearing carry every earlier test's money, and
 * a few tests write journal rows straight to the tables. The deltas assume nothing else posts
 * meanwhile, as holds while test classes run one at a time, as they do now.
 *
 * <p>A test fixture, so the orchestrator's gate evidence (#105) checks the same invariants over the
 * entries its payments post. Only {@link #assertSettled}'s deltas need nothing else to post
 * meanwhile, and every capture settled, which only the ledger's own tests do. {@link
 * #assertAlwaysHold}'s one delta, each account's drift, doesn't move when something else posts
 * through the ledger, since a posting writes an account's lines and its balance row together.
 */
public final class LedgerInvariants {

    /**
     * What the checks compare against: each account's drift (its balance row less the totals of
     * its lines), FBO cash, every merchant's share of the FBO account and each PSP's clearing
     * balance, all posted.
     */
    public record Snapshot(
            Map<Long, Drift> drifts,
            long fboCash,
            long merchantFunds,
            Map<String, Long> pspClearing) {}

    /** A balance row less the totals of the account's lines: zero, unless written around the ledger. */
    public record Drift(long postedDebits, long postedCredits, long pendingDebits, long pendingCredits) {

        static final Drift NONE = new Drift(0, 0, 0, 0);
    }

    /** Everything a replay must leave as it was: the mutable ledger tables and the entry count. */
    public record State(
            long entries,
            List<Map<String, Object>> balances,
            List<Map<String, Object>> maturityBuckets,
            List<Map<String, Object>> reserveHolds,
            List<Map<String, Object>> captures) {}

    private final JdbcClient jdbc;

    public LedgerInvariants(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Snapshot snapshot() {
        return new Snapshot(drifts(), fboCash(), merchantFunds(), pspClearing());
    }

    /**
     * The invariants that hold after every event: every entry balances; no balance row has moved
     * away from its lines since {@code before} (posted totals for every account, pending totals for
     * those that track them); no merchant payable account is negative; and each merchant's
     * maturity buckets sum to its maturing balance and its reserve holds to its risk reserve.
     */
    public void assertAlwaysHold(Snapshot before) {
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT e.business_key
                                        FROM ledger_entry e
                                        LEFT JOIN ledger_line l ON l.entry_id = e.id
                                        GROUP BY e.id, e.business_key
                                        HAVING count(l.entry_id) < 2
                                            OR sum(CASE l.side WHEN 'DEBIT' THEN l.amount
                                                               ELSE -l.amount END) <> 0
                                        """)
                                .query(String.class)
                                .list())
                .as("entries that don't balance")
                .isEmpty();

        Map<Long, Drift> drifts = drifts();
        drifts.forEach(
                (accountId, drift) ->
                        assertThat(drift)
                                .as("account %d's balance row less its lines", accountId)
                                .isEqualTo(before.drifts().getOrDefault(accountId, Drift.NONE)));

        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT a.type || ':' || a.owner
                                        FROM ledger_balance b JOIN ledger_account a ON a.id = b.account_id
                                        WHERE b.merchant_payable AND b.posted_credits < b.posted_debits
                                        """)
                                .query(String.class)
                                .list())
                .as("merchant payable accounts below zero")
                .isEmpty();

        assertThat(mismatches("MATURING", "ledger_maturity_bucket"))
                .as("merchants whose maturity buckets don't sum to maturing")
                .isEmpty();
        assertThat(mismatches("RISK_RESERVE", "ledger_reserve_hold"))
                .as("merchants whose reserve holds don't sum to risk reserve")
                .isEmpty();
    }

    /**
     * The invariants that hold once everything has settled: every capture of the merchants is
     * settled and every refund and payer ACH return netted in a settlement line. The FBO account
     * then holds exactly what merchants are owed (available, maturing, risk reserve and payouts in
     * transit) and each PSP's clearing balance is back where it was before; the merchants'
     * unsettled is zero, posted and pending.
     */
    public void assertSettled(Snapshot before, Collection<String> merchantIds) {
        assertThat(fboCash() - before.fboCash())
                .as("FBO cash moved by what merchants are owed")
                .isEqualTo(merchantFunds() - before.merchantFunds());
        assertThat(pspClearing()).as("each PSP's clearing balance").isEqualTo(before.pspClearing());
        for (String merchantId : merchantIds) {
            assertThat(
                            jdbc.sql(
                                            """
                                            SELECT b.posted_credits - b.posted_debits,
                                                   b.pending_credits - b.pending_debits
                                            FROM ledger_balance b
                                            JOIN ledger_account a ON a.id = b.account_id
                                            WHERE a.type = 'UNSETTLED' AND a.owner = :merchantId
                                            """)
                                    .param("merchantId", merchantId)
                                    .query((rs, row) -> List.of(rs.getLong(1), rs.getLong(2)))
                                    .single())
                    .as("%s's unsettled, posted and pending", merchantId)
                    .containsExactly(0L, 0L);
        }
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT payment_id FROM ledger_capture
                                        WHERE merchant_id IN (:merchantIds) AND location = 'UNSETTLED'
                                        """)
                                .param("merchantIds", merchantIds)
                                .query(String.class)
                                .list())
                .as("captures still unsettled")
                .isEmpty();
    }

    public State state() {
        return new State(
                jdbc.sql("SELECT count(*) FROM ledger_entry").query(Long.class).single(),
                rows("SELECT * FROM ledger_balance ORDER BY account_id"),
                rows("SELECT * FROM ledger_maturity_bucket ORDER BY merchant_id, maturity_date"),
                rows("SELECT * FROM ledger_reserve_hold ORDER BY merchant_id, release_date"),
                rows("SELECT * FROM ledger_capture ORDER BY payment_id"));
    }

    private List<Map<String, Object>> rows(String sql) {
        return jdbc.sql(sql).query().listOfRows();
    }

    /**
     * Each account's balance row less the totals of its lines: posted entries' lines for the posted
     * totals, open authorizations' for the pending totals. A hot account's balance row tracks no
     * pending totals, so its pending columns are compared with zero.
     */
    private Map<Long, Drift> drifts() {
        List<String> hot =
                Arrays.stream(AccountType.values()).filter(AccountType::hot).map(Enum::name).toList();
        Map<Long, Drift> drifts = new HashMap<>();
        jdbc.sql(
                        """
                        WITH line AS (
                            SELECT l.account_id, l.side, l.amount,
                                   e.kind NOT IN ('AUTHORIZATION', 'VOID') AS posted,
                                   e.kind = 'AUTHORIZATION' AND c.id IS NULL AS open_pending
                            FROM ledger_line l
                            JOIN ledger_entry e ON e.id = l.entry_id
                            LEFT JOIN ledger_entry c ON c.pending_entry_id = e.id
                        ),
                        total AS (
                            SELECT account_id,
                                   coalesce(sum(amount) FILTER (WHERE posted AND side = 'DEBIT'), 0)
                                       AS posted_debits,
                                   coalesce(sum(amount) FILTER (WHERE posted AND side = 'CREDIT'), 0)
                                       AS posted_credits,
                                   coalesce(sum(amount) FILTER (WHERE open_pending AND side = 'DEBIT'), 0)
                                       AS pending_debits,
                                   coalesce(sum(amount) FILTER (WHERE open_pending AND side = 'CREDIT'), 0)
                                       AS pending_credits
                            FROM line
                            GROUP BY account_id
                        )
                        SELECT b.account_id,
                               b.posted_debits - coalesce(t.posted_debits, 0) AS posted_debits,
                               b.posted_credits - coalesce(t.posted_credits, 0) AS posted_credits,
                               b.pending_debits - CASE WHEN a.type IN (:hot) THEN 0
                                                       ELSE coalesce(t.pending_debits, 0) END
                                   AS pending_debits,
                               b.pending_credits - CASE WHEN a.type IN (:hot) THEN 0
                                                        ELSE coalesce(t.pending_credits, 0) END
                                   AS pending_credits
                        FROM ledger_balance b
                        JOIN ledger_account a ON a.id = b.account_id
                        LEFT JOIN total t ON t.account_id = b.account_id
                        """)
                .param("hot", hot)
                .query(
                        rs -> {
                            drifts.put(
                                    rs.getLong("account_id"),
                                    new Drift(
                                            rs.getLong("posted_debits"),
                                            rs.getLong("posted_credits"),
                                            rs.getLong("pending_debits"),
                                            rs.getLong("pending_credits")));
                        });
        return drifts;
    }

    /** Each PSP's posted clearing balance, by PSP. */
    private Map<String, Long> pspClearing() {
        Map<String, Long> pspClearing = new HashMap<>();
        jdbc.sql(
                        """
                        SELECT a.owner, b.posted_debits - b.posted_credits AS posted
                        FROM ledger_balance b JOIN ledger_account a ON a.id = b.account_id
                        WHERE a.type = 'PSP_CLEARING'
                        """)
                .query(rs -> {
                    pspClearing.put(rs.getString("owner"), rs.getLong("posted"));
                });
        return pspClearing;
    }

    private long fboCash() {
        return jdbc.sql(
                        """
                        SELECT b.posted_debits - b.posted_credits
                        FROM ledger_balance b JOIN ledger_account a ON a.id = b.account_id
                        WHERE a.type = 'FBO_CASH'
                        """)
                .query(Long.class)
                .single();
    }

    /** What every merchant is owed out of the FBO account: available, maturing, risk reserve, payouts in transit. */
    private long merchantFunds() {
        return jdbc.sql(
                        """
                        SELECT coalesce(sum(b.posted_credits - b.posted_debits), 0)
                        FROM ledger_balance b JOIN ledger_account a ON a.id = b.account_id
                        WHERE a.type IN ('AVAILABLE', 'MATURING', 'RISK_RESERVE', 'PAYOUTS_IN_TRANSIT')
                        """)
                .query(Long.class)
                .single();
    }

    /** The merchants whose account of {@code type} doesn't equal what its rows in {@code table} sum to. */
    private List<String> mismatches(String type, String table) {
        return jdbc.sql(
                        """
                        SELECT a.owner
                        FROM ledger_balance b JOIN ledger_account a ON a.id = b.account_id
                        WHERE a.type = :type
                          AND b.posted_credits - b.posted_debits
                              <> coalesce((SELECT sum(t.amount) FROM %s t
                                           WHERE t.merchant_id = a.owner), 0)
                        """
                                .formatted(table))
                .param("type", type)
                .query(String.class)
                .list();
    }
}
