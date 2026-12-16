package plumb.ledger;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The ledger's SQL: every read and write of the ledger tables goes through here. */
final class Journal {

    /** An entry about to be written. */
    record NewEntry(
            EntryId id,
            String businessKey,
            EntryKind kind,
            byte[] payloadHash,
            Optional<EntryId> closesPendingEntry,
            Optional<Instant> expiresAt,
            List<Line> lines) {}

    /** A line of a new entry, with its account's id. */
    record NewLine(long accountId, Line line) {}

    /** Amounts to add to a balance row's totals; negative to take away. */
    record BalanceChange(
            long postedDebits, long postedCredits, long pendingDebits, long pendingCredits) {

        /** A change of {@code amount} to the posted total on {@code side}. */
        static BalanceChange posted(Side side, long amount) {
            return side == Side.DEBIT
                    ? new BalanceChange(amount, 0, 0, 0)
                    : new BalanceChange(0, amount, 0, 0);
        }

        /** A change of {@code amount} to the pending total on {@code side}. */
        static BalanceChange pending(Side side, long amount) {
            return side == Side.DEBIT
                    ? new BalanceChange(0, 0, amount, 0)
                    : new BalanceChange(0, 0, 0, amount);
        }

        BalanceChange plus(BalanceChange other) {
            return new BalanceChange(
                    postedDebits + other.postedDebits,
                    postedCredits + other.postedCredits,
                    pendingDebits + other.pendingDebits,
                    pendingCredits + other.pendingCredits);
        }
    }

    /** What identifies the event an existing entry recorded. */
    record Recording(String businessKey, byte[] payloadHash) {

        boolean sameAs(String businessKey, byte[] payloadHash) {
            return this.businessKey.equals(businessKey)
                    && Arrays.equals(this.payloadHash, payloadHash);
        }
    }

    private final JdbcClient jdbc;

    Journal(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Opens the account and its balance row, unless it is already open. */
    void open(Account account) {
        jdbc.sql(
                        """
                        WITH opened AS (
                            INSERT INTO ledger_account (type, owner, normal_side)
                            VALUES (:type, :owner, :normalSide)
                            ON CONFLICT (type, owner) DO NOTHING
                            RETURNING id
                        )
                        INSERT INTO ledger_balance (account_id, merchant_payable)
                        SELECT id, :merchantPayable FROM opened
                        """)
                .param("type", account.type().name())
                .param("owner", account.owner())
                .param("normalSide", account.type().normalSide().name())
                .param("merchantPayable", account.type().merchantPayable())
                .update();
    }

    Optional<Long> accountId(Account account) {
        return jdbc.sql("SELECT id FROM ledger_account WHERE type = :type AND owner = :owner")
                .param("type", account.type().name())
                .param("owner", account.owner())
                .query(Long.class)
                .optional();
    }

    /**
     * The account's balance row, optionally locked until the caller's transaction ends. A hot
     * account's balance row carries posted totals only, so its pending totals are read from the
     * lines of its open pending entries.
     */
    Optional<Balance> balance(Account account, boolean forUpdate) {
        return jdbc.sql(
                                """
                                SELECT b.account_id, b.posted_debits, b.posted_credits,
                                       b.pending_debits, b.pending_credits
                                FROM ledger_balance b
                                JOIN ledger_account a ON a.id = b.account_id
                                WHERE a.type = :type AND a.owner = :owner
                                """
                                        + (forUpdate ? " FOR UPDATE OF b" : ""))
                        .param("type", account.type().name())
                        .param("owner", account.owner())
                        .query(
                                (rs, rowNumber) -> {
                                    long accountId = rs.getLong("account_id");
                                    long postedDebits = rs.getLong("posted_debits");
                                    long postedCredits = rs.getLong("posted_credits");
                                    if (account.type().hot()) {
                                        return withOpenPendingTotals(account, accountId, postedDebits, postedCredits);
                                    }
                                    return new Balance(
                                            account,
                                            postedDebits,
                                            postedCredits,
                                            rs.getLong("pending_debits"),
                                            rs.getLong("pending_credits"));
                                })
                        .optional();
    }

    private Balance withOpenPendingTotals(
            Account account, long accountId, long postedDebits, long postedCredits) {
        return jdbc.sql(
                        """
                        SELECT coalesce(sum(l.amount) FILTER (WHERE l.side = 'DEBIT'), 0)  AS debits,
                               coalesce(sum(l.amount) FILTER (WHERE l.side = 'CREDIT'), 0) AS credits
                        FROM ledger_line l
                        JOIN ledger_entry e ON e.id = l.entry_id
                        WHERE l.account_id = :accountId
                          AND e.kind = :pendingKind
                          AND NOT EXISTS (
                              SELECT 1 FROM ledger_entry c WHERE c.pending_entry_id = e.id)
                        """)
                .param("accountId", accountId)
                .param("pendingKind", EntryKind.AUTHORIZATION.name())
                .query(
                        (rs, rowNumber) ->
                                new Balance(
                                        account,
                                        postedDebits,
                                        postedCredits,
                                        rs.getLong("debits"),
                                        rs.getLong("credits")))
                .single();
    }

    /**
     * Inserts the entry, unless an entry with its id already exists or the pending entry it
     * closes is already closed. A concurrent insert of the same id waits for the other transaction
     * and then reports a conflict, so duplicates never both get in.
     *
     * @return whether this call inserted it
     */
    boolean insert(NewEntry entry) {
        return jdbc.sql(
                                """
                                INSERT INTO ledger_entry
                                    (id, business_key, kind, payload_hash, pending_entry_id, expires_at)
                                VALUES (:id, :businessKey, :kind, :payloadHash, :pendingEntryId, :expiresAt)
                                ON CONFLICT DO NOTHING
                                """)
                        .param("id", entry.id().value())
                        .param("businessKey", entry.businessKey())
                        .param("kind", entry.kind().name())
                        .param("payloadHash", entry.payloadHash())
                        .param(
                                "pendingEntryId",
                                entry.closesPendingEntry().map(EntryId::value).orElse(null))
                        .param(
                                "expiresAt",
                                entry.expiresAt()
                                        .map(at -> at.atOffset(ZoneOffset.UTC))
                                        .orElse(null))
                        .update()
                == 1;
    }

    void insertLines(EntryId entryId, List<NewLine> lines) {
        for (int i = 0; i < lines.size(); i++) {
            NewLine line = lines.get(i);
            jdbc.sql(
                            """
                            INSERT INTO ledger_line (entry_id, line_number, account_id, side, amount)
                            VALUES (:entryId, :lineNumber, :accountId, :side, :amount)
                            """)
                    .param("entryId", entryId.value())
                    .param("lineNumber", i + 1)
                    .param("accountId", line.accountId())
                    .param("side", line.line().side().name())
                    .param("amount", line.line().amount())
                    .update();
        }
    }

    /**
     * Locks the balance rows with {@code SELECT ... FOR UPDATE}, in account-id order, until the
     * caller's transaction ends.
     */
    void lockBalances(Collection<Long> accountIds) {
        if (accountIds.isEmpty()) {
            return;
        }
        jdbc.sql(
                        """
                        SELECT account_id FROM ledger_balance
                        WHERE account_id IN (:accountIds)
                        ORDER BY account_id
                        FOR UPDATE
                        """)
                .param("accountIds", accountIds)
                .query(Long.class)
                .list();
    }

    /** Adds to the account's balance row, which the caller has locked. */
    void change(long accountId, BalanceChange change) {
        jdbc.sql(
                        """
                        UPDATE ledger_balance
                        SET posted_debits   = posted_debits   + :postedDebits,
                            posted_credits  = posted_credits  + :postedCredits,
                            pending_debits  = pending_debits  + :pendingDebits,
                            pending_credits = pending_credits + :pendingCredits
                        WHERE account_id = :accountId
                        """)
                .param("postedDebits", change.postedDebits())
                .param("postedCredits", change.postedCredits())
                .param("pendingDebits", change.pendingDebits())
                .param("pendingCredits", change.pendingCredits())
                .param("accountId", accountId)
                .update();
    }

    Optional<Recording> recording(EntryId id) {
        return jdbc.sql("SELECT business_key, payload_hash FROM ledger_entry WHERE id = :id")
                .param("id", id.value())
                .query(
                        (rs, rowNumber) ->
                                new Recording(
                                        rs.getString("business_key"), rs.getBytes("payload_hash")))
                .optional();
    }

    Optional<Entry> entry(EntryId id) {
        List<Line> lines =
                jdbc.sql(
                                """
                                SELECT a.type, a.owner, l.side, l.amount
                                FROM ledger_line l
                                JOIN ledger_account a ON a.id = l.account_id
                                WHERE l.entry_id = :id
                                ORDER BY l.line_number
                                """)
                        .param("id", id.value())
                        .query(
                                (rs, rowNumber) ->
                                        new Line(
                                                new Account(
                                                        AccountType.valueOf(rs.getString("type")),
                                                        rs.getString("owner")),
                                                Side.valueOf(rs.getString("side")),
                                                rs.getLong("amount")))
                        .list();
        return jdbc.sql(
                        """
                        SELECT id, business_key, kind, sequence, pending_entry_id, expires_at
                        FROM ledger_entry
                        WHERE id = :id
                        """)
                .param("id", id.value())
                .query((rs, rowNumber) -> entry(rs, lines))
                .optional();
    }

    /** The entry that closed the pending entry, if it is closed. */
    Optional<Entry> closingEntry(EntryId pendingEntry) {
        return jdbc.sql("SELECT id FROM ledger_entry WHERE pending_entry_id = :pendingEntryId")
                .param("pendingEntryId", pendingEntry.value())
                .query(UUID.class)
                .optional()
                .flatMap(id -> entry(new EntryId(id)));
    }

    /**
     * The pending entries still open whose {@code expires_at} is before {@code asOf}, in id order,
     * so two expiry runs meet them in the same order.
     */
    List<Entry> openPendingEntriesExpiredBefore(Instant asOf) {
        return jdbc.sql(
                        """
                        SELECT e.id
                        FROM ledger_entry e
                        WHERE e.expires_at < :asOf
                          AND NOT EXISTS (
                              SELECT 1 FROM ledger_entry c WHERE c.pending_entry_id = e.id)
                        ORDER BY e.id
                        """)
                .param("asOf", asOf.atOffset(ZoneOffset.UTC))
                .query(UUID.class)
                .list()
                .stream()
                .map(id -> entry(new EntryId(id)).orElseThrow())
                .toList();
    }

    private static Entry entry(ResultSet rs, List<Line> lines) throws SQLException {
        return new Entry(
                new EntryId(rs.getObject("id", UUID.class)),
                rs.getString("business_key"),
                EntryKind.valueOf(rs.getString("kind")),
                rs.getLong("sequence"),
                Optional.ofNullable(rs.getObject("pending_entry_id", UUID.class)).map(EntryId::new),
                Optional.ofNullable(rs.getObject("expires_at", OffsetDateTime.class))
                        .map(OffsetDateTime::toInstant),
                lines);
    }

    void insertCapture(CaptureRecord capture) {
        jdbc.sql(
                        """
                        INSERT INTO ledger_capture
                            (payment_id, merchant_id, entry_id, captured_on, maturity_date,
                             reserve_percentage, location, unsettled)
                        VALUES (:paymentId, :merchantId, :entryId, :capturedOn, :maturityDate,
                                :reservePercentage, :location, :unsettled)
                        """)
                .param("paymentId", capture.paymentId())
                .param("merchantId", capture.merchantId())
                .param("entryId", capture.captureEntry().value())
                .param("capturedOn", capture.capturedOn())
                .param("maturityDate", capture.maturityDate())
                .param("reservePercentage", capture.reservePercentage())
                .param("location", capture.location().name())
                .param("unsettled", capture.unsettled())
                .update();
    }

    /**
     * Moves the payment's capture record from one location to another, if it is still at the
     * first. A concurrent move of the same record waits for the other transaction, then finds it
     * moved.
     *
     * @return whether this call moved it
     */
    boolean moveCapture(
            String paymentId, CaptureRecord.Location from, CaptureRecord.Location to) {
        return jdbc.sql(
                                """
                                UPDATE ledger_capture SET location = :to
                                WHERE payment_id = :paymentId AND location = :from
                                """)
                        .param("paymentId", paymentId)
                        .param("from", from.name())
                        .param("to", to.name())
                        .update()
                == 1;
    }

    /** Adds to the merchant's maturity bucket for the date, opening it if it isn't open. */
    void addToMaturityBucket(String merchantId, LocalDate maturityDate, long amount) {
        jdbc.sql(
                        """
                        INSERT INTO ledger_maturity_bucket (merchant_id, maturity_date, amount)
                        VALUES (:merchantId, :maturityDate, :amount)
                        ON CONFLICT (merchant_id, maturity_date)
                        DO UPDATE SET amount = ledger_maturity_bucket.amount + EXCLUDED.amount
                        """)
                .param("merchantId", merchantId)
                .param("maturityDate", maturityDate)
                .param("amount", amount)
                .update();
    }

    /** What the merchant's bucket for the maturity date holds: zero if it isn't open. */
    long maturityBucket(String merchantId, LocalDate maturityDate) {
        return jdbc.sql(
                        """
                        SELECT coalesce(sum(amount), 0) FROM ledger_maturity_bucket
                        WHERE merchant_id = :merchantId AND maturity_date = :maturityDate
                        """)
                .param("merchantId", merchantId)
                .param("maturityDate", maturityDate)
                .query(Long.class)
                .single();
    }

    /**
     * Takes from the merchant's bucket for the maturity date, which holds at least the amount,
     * and deletes it if that empties it. The caller holds the lock on the merchant's maturing
     * balance row.
     */
    void takeFromMaturityBucket(String merchantId, LocalDate maturityDate, long amount) {
        jdbc.sql(
                        """
                        UPDATE ledger_maturity_bucket SET amount = amount - :amount
                        WHERE merchant_id = :merchantId AND maturity_date = :maturityDate
                        """)
                .param("merchantId", merchantId)
                .param("maturityDate", maturityDate)
                .param("amount", amount)
                .update();
        jdbc.sql(
                        """
                        DELETE FROM ledger_maturity_bucket
                        WHERE merchant_id = :merchantId AND maturity_date = :maturityDate
                          AND amount = 0
                        """)
                .param("merchantId", merchantId)
                .param("maturityDate", maturityDate)
                .update();
    }

    /** The merchants with a bucket due on {@code date} or earlier that holds money, in id order. */
    List<String> merchantsWithBucketsDueBy(LocalDate date) {
        return jdbc.sql(
                        """
                        SELECT DISTINCT merchant_id FROM ledger_maturity_bucket
                        WHERE maturity_date <= :date AND amount > 0
                        ORDER BY merchant_id
                        """)
                .param("date", date)
                .query(String.class)
                .list();
    }

    /**
     * What the merchant's buckets due on {@code date} or earlier hold. The caller holds the lock
     * on the merchant's maturing balance row, under which the buckets change.
     */
    long dueBucketsTotal(String merchantId, LocalDate date) {
        return jdbc.sql(
                        """
                        SELECT coalesce(sum(amount), 0) FROM ledger_maturity_bucket
                        WHERE merchant_id = :merchantId AND maturity_date <= :date
                        """)
                .param("merchantId", merchantId)
                .param("date", date)
                .query(Long.class)
                .single();
    }

    /**
     * Empties the merchant's buckets due on {@code date} or earlier, and moves the capture records
     * whose money was in them from maturing to available. The caller holds the lock on the
     * merchant's maturing balance row.
     */
    void matureDueBuckets(String merchantId, LocalDate date) {
        jdbc.sql(
                        """
                        DELETE FROM ledger_maturity_bucket
                        WHERE merchant_id = :merchantId AND maturity_date <= :date
                        """)
                .param("merchantId", merchantId)
                .param("date", date)
                .update();
        jdbc.sql(
                        """
                        UPDATE ledger_capture SET location = 'AVAILABLE'
                        WHERE merchant_id = :merchantId
                          AND location = 'MATURING'
                          AND maturity_date <= :date
                        """)
                .param("merchantId", merchantId)
                .param("date", date)
                .update();
    }

    /** The merchant's maturity buckets that hold money, soonest first. */
    List<MaturityBucket> maturityBuckets(String merchantId) {
        return jdbc.sql(
                        """
                        SELECT maturity_date, amount FROM ledger_maturity_bucket
                        WHERE merchant_id = :merchantId AND amount > 0
                        ORDER BY maturity_date
                        """)
                .param("merchantId", merchantId)
                .query(
                        (rs, rowNumber) ->
                                new MaturityBucket(
                                        rs.getObject("maturity_date", LocalDate.class),
                                        rs.getLong("amount")))
                .list();
    }

    /**
     * Adds to the merchant's reserve hold for the release date, opening it if it isn't open. The
     * caller holds the lock on the merchant's risk reserve balance row.
     */
    void addToReserveHold(String merchantId, LocalDate releaseDate, long amount) {
        jdbc.sql(
                        """
                        INSERT INTO ledger_reserve_hold (merchant_id, release_date, amount)
                        VALUES (:merchantId, :releaseDate, :amount)
                        ON CONFLICT (merchant_id, release_date)
                        DO UPDATE SET amount = ledger_reserve_hold.amount + EXCLUDED.amount
                        """)
                .param("merchantId", merchantId)
                .param("releaseDate", releaseDate)
                .param("amount", amount)
                .update();
    }

    /**
     * Takes from the merchant's reserve hold for the release date, which holds at least the
     * amount, and deletes it if that empties it. The caller holds the lock on the merchant's risk
     * reserve balance row.
     */
    void takeFromReserveHold(String merchantId, LocalDate releaseDate, long amount) {
        jdbc.sql(
                        """
                        UPDATE ledger_reserve_hold SET amount = amount - :amount
                        WHERE merchant_id = :merchantId AND release_date = :releaseDate
                        """)
                .param("merchantId", merchantId)
                .param("releaseDate", releaseDate)
                .param("amount", amount)
                .update();
        jdbc.sql(
                        """
                        DELETE FROM ledger_reserve_hold
                        WHERE merchant_id = :merchantId AND release_date = :releaseDate
                          AND amount = 0
                        """)
                .param("merchantId", merchantId)
                .param("releaseDate", releaseDate)
                .update();
    }

    /** The merchants with a reserve hold due on {@code date} or earlier, in id order. */
    List<String> merchantsWithReserveDueBy(LocalDate date) {
        return jdbc.sql(
                        """
                        SELECT DISTINCT merchant_id FROM ledger_reserve_hold
                        WHERE release_date <= :date AND amount > 0
                        ORDER BY merchant_id
                        """)
                .param("date", date)
                .query(String.class)
                .list();
    }

    /**
     * What the merchant's reserve holds due on {@code date} or earlier hold. The caller holds the
     * lock on the merchant's risk reserve balance row.
     */
    long dueReserveTotal(String merchantId, LocalDate date) {
        return jdbc.sql(
                        """
                        SELECT coalesce(sum(amount), 0) FROM ledger_reserve_hold
                        WHERE merchant_id = :merchantId AND release_date <= :date
                        """)
                .param("merchantId", merchantId)
                .param("date", date)
                .query(Long.class)
                .single();
    }

    /**
     * Empties the merchant's reserve holds due on {@code date} or earlier. The caller holds the
     * lock on the merchant's risk reserve balance row.
     */
    void releaseDueReserve(String merchantId, LocalDate date) {
        jdbc.sql(
                        """
                        DELETE FROM ledger_reserve_hold
                        WHERE merchant_id = :merchantId AND release_date <= :date
                        """)
                .param("merchantId", merchantId)
                .param("date", date)
                .update();
    }

    /** The merchant's reserve holds that hold money, soonest release date first. */
    List<ReserveHold> reserveHolds(String merchantId) {
        return jdbc.sql(
                        """
                        SELECT release_date, amount FROM ledger_reserve_hold
                        WHERE merchant_id = :merchantId AND amount > 0
                        ORDER BY release_date
                        """)
                .param("merchantId", merchantId)
                .query(
                        (rs, rowNumber) ->
                                new ReserveHold(
                                        rs.getObject("release_date", LocalDate.class),
                                        rs.getLong("amount")))
                .list();
    }

    Optional<CaptureRecord> capture(String paymentId) {
        return jdbc.sql(
                        """
                        SELECT payment_id, merchant_id, entry_id, captured_on, maturity_date,
                               reserve_percentage, location, unsettled
                        FROM ledger_capture
                        WHERE payment_id = :paymentId
                        """)
                .param("paymentId", paymentId)
                .query(Journal::captureRecord)
                .optional();
    }

    /**
     * The merchant's unsettled captures that still hold money in unsettled, oldest capture first
     * (then by payment id). The caller holds the lock on the merchant's unsettled balance row.
     */
    List<CaptureRecord> unsettledCaptures(String merchantId) {
        return jdbc.sql(
                        """
                        SELECT payment_id, merchant_id, entry_id, captured_on, maturity_date,
                               reserve_percentage, location, unsettled
                        FROM ledger_capture
                        WHERE merchant_id = :merchantId AND location = 'UNSETTLED'
                          AND unsettled > 0
                        ORDER BY captured_on, payment_id
                        """)
                .param("merchantId", merchantId)
                .query(Journal::captureRecord)
                .list();
    }

    /**
     * Takes from what an unsettled capture holds in unsettled. The caller holds the lock on the
     * merchant's unsettled balance row, which this changes with.
     */
    void takeFromCaptureUnsettled(String paymentId, long amount) {
        int updated =
                jdbc.sql(
                                """
                                UPDATE ledger_capture SET unsettled = unsettled - :amount
                                WHERE payment_id = :paymentId AND location = 'UNSETTLED'
                                """)
                        .param("paymentId", paymentId)
                        .param("amount", amount)
                        .update();
        if (updated != 1) {
            throw new IllegalStateException("payment " + paymentId + " is not unsettled");
        }
    }

    private static CaptureRecord captureRecord(ResultSet rs, int rowNumber) throws SQLException {
        return new CaptureRecord(
                rs.getString("payment_id"),
                rs.getString("merchant_id"),
                new EntryId(rs.getObject("entry_id", UUID.class)),
                rs.getObject("captured_on", LocalDate.class),
                rs.getObject("maturity_date", LocalDate.class),
                rs.getBigDecimal("reserve_percentage"),
                CaptureRecord.Location.valueOf(rs.getString("location")),
                rs.getLong("unsettled"));
    }
}
