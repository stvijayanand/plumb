package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import plumb.testsupport.PlumbPostgres;

/**
 * The database backstops that hold the journal's invariants even if the Java posting code is wrong
 * (ADR 0004, design doc section 5 hardening). These tests bypass the {@link Ledger} interface on
 * purpose: they write SQL as the app role the module itself connects as, and assert only that the
 * database refuses what the posting code must never do.
 */
class JournalHardeningTest extends LedgerTestBase {

    @Autowired JdbcTemplate jdbc;

    @Test
    void aBalancedEntryCommits() {
        assertThatCode(this::aCommittedEntry).doesNotThrowAnyException();
    }

    @Test
    void anUnbalancedEntryCannotCommit() {
        assertThatThrownBy(
                        () ->
                                inTransaction(
                                        () -> {
                                            UUID entry = insertEntry();
                                            insertLine(entry, 1, "DEBIT", 500);
                                            insertLine(entry, 2, "CREDIT", 499);
                                        }))
                .satisfies(JournalHardeningTest::refusedByTheDatabase);
    }

    @Test
    void anEntryWithASingleLineCannotCommit() {
        assertThatThrownBy(
                        () ->
                                inTransaction(
                                        () -> {
                                            UUID entry = insertEntry();
                                            insertLine(entry, 1, "DEBIT", 500);
                                        }))
                .satisfies(JournalHardeningTest::refusedByTheDatabase);
    }

    @Test
    void anEntryWithNoLinesCannotCommit() {
        assertThatThrownBy(() -> inTransaction(() -> insertEntry()))
                .satisfies(JournalHardeningTest::refusedByTheDatabase);
    }

    @Test
    void aLineAddedLaterCannotUnbalanceACommittedEntry() {
        UUID entry = aCommittedEntry();

        assertThatThrownBy(() -> inTransaction(() -> insertLine(entry, 3, "DEBIT", 1)))
                .satisfies(JournalHardeningTest::refusedByTheDatabase);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE ledger_entry SET kind = kind WHERE id = ?",
                "UPDATE ledger_line SET amount = amount WHERE entry_id = ?",
                "DELETE FROM ledger_line WHERE entry_id = ?",
                "DELETE FROM ledger_entry WHERE id = ?",
                "TRUNCATE ledger_line",
                "TRUNCATE ledger_entry CASCADE"
            })
    void theAppRoleCannotChangeTheJournal(String statement) {
        UUID entry = aCommittedEntry();

        assertThatThrownBy(() -> inRolledBackTransaction(() -> execute(jdbc, statement, entry)))
                .satisfies(thrown -> refusedWith(thrown, INSUFFICIENT_PRIVILEGE));
    }

    @Test
    void theAppRoleOwnsNoJournalTable() {
        List<String> owners =
                jdbc.queryForList(
                        """
                        SELECT tableowner FROM pg_tables
                        WHERE schemaname = current_schema()
                          AND tablename IN ('ledger_entry', 'ledger_line')
                        """,
                        String.class);

        assertThat(owners).hasSize(2).doesNotContain(PlumbPostgres.APP_USER);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE ledger_entry SET kind = kind WHERE id = ?",
                "UPDATE ledger_line SET amount = amount WHERE entry_id = ?",
                "DELETE FROM ledger_line WHERE entry_id = ?",
                "DELETE FROM ledger_entry WHERE id = ?",
                "TRUNCATE ledger_line",
                "TRUNCATE ledger_entry CASCADE"
            })
    void theTableOwnerCannotChangeTheJournalEither(String statement) throws SQLException {
        UUID entry = aCommittedEntry();

        try (Connection owner =
                DriverManager.getConnection(
                        PlumbPostgres.jdbcUrl(),
                        PlumbPostgres.MIGRATOR_USER,
                        PlumbPostgres.MIGRATOR_PASSWORD)) {
            owner.setAutoCommit(false);
            try (PreparedStatement sql = owner.prepareStatement(statement)) {
                if (statement.contains("?")) {
                    sql.setObject(1, entry);
                }
                assertThatThrownBy(sql::execute)
                        .satisfies(thrown -> refusedWith(thrown, APPEND_ONLY));
            } finally {
                owner.rollback();
            }
        }
    }

    /** Postgres's SQLSTATE for insufficient_privilege. */
    private static final String INSUFFICIENT_PRIVILEGE = "42501";

    /** The SQLSTATE the journal's append-only triggers raise: restrict_violation. */
    private static final String APPEND_ONLY = "23001";

    private static void refusedWith(Throwable thrown, String sqlState) {
        assertThat(thrown).isInstanceOfAny(SQLException.class, DataAccessException.class);
        SQLException cause =
                thrown instanceof SQLException e ? e : (SQLException) thrown.getCause();
        assertThat(cause.getSQLState()).isEqualTo(sqlState);
    }

    private UUID aCommittedEntry() {
        return inTransaction(
                () -> {
                    UUID id = insertEntry();
                    insertLine(id, 1, "DEBIT", 500);
                    insertLine(id, 2, "CREDIT", 500);
                    return id;
                });
    }

    /** Runs the work in a transaction that is rolled back, so nothing it does can stick. */
    private void inRolledBackTransaction(Runnable work) {
        transactions.executeWithoutResult(
                status -> {
                    status.setRollbackOnly();
                    work.run();
                });
    }

    private static void execute(JdbcTemplate jdbc, String statement, UUID entry) {
        if (statement.contains("?")) {
            jdbc.update(statement, entry);
        } else {
            jdbc.execute(statement);
        }
    }

    /** Postgres raised the refusal, not the test or Spring. */
    private static void refusedByTheDatabase(Throwable thrown) {
        assertThat(thrown).hasRootCauseInstanceOf(SQLException.class);
    }

    private UUID insertEntry() {
        UUID id = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO ledger_entry (id, business_key, kind, payload_hash) VALUES (?, ?, ?, ?)",
                id,
                "hardening-test:" + id,
                EntryKind.AUTHORIZATION.name(),
                new byte[] {1});
        return id;
    }

    private void insertLine(UUID entry, int lineNumber, String side, long amount) {
        jdbc.update(
                """
                INSERT INTO ledger_line (entry_id, line_number, account_id, side, amount)
                VALUES (?, ?, (SELECT id FROM ledger_account WHERE type = 'FBO_CASH'), ?, ?)
                """,
                entry,
                lineNumber,
                side,
                amount);
    }
}
