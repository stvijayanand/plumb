package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import plumb.testsupport.PlumbPostgres;

/**
 * Checks the plumbing #59 builds on, not any ledger behaviour: Postgres starts, Flyway runs as the
 * migration role, and the application connects as an app role that owns nothing and can create
 * nothing.
 */
@SpringBootTest(classes = DatabaseSetupTest.TestApplication.class)
class DatabaseSetupTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(LedgerConfiguration.class)
    static class TestApplication {

        @Bean
        Clock clock() {
            return Clock.fixed(Instant.parse("2026-12-16T09:00:00Z"), ZoneOffset.UTC);
        }
    }

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        PlumbPostgres.registerProperties(registry);
    }

    @Autowired JdbcTemplate jdbc;

    @Test
    void connectsAsTheAppRole() {
        assertThat(jdbc.queryForObject("SELECT current_user", String.class))
                .isEqualTo(PlumbPostgres.APP_USER);
    }

    @Test
    void flywayRanAsTheMigrationRole() {
        assertThat(tableOwner(LedgerConfiguration.HISTORY_TABLE))
                .isEqualTo(PlumbPostgres.MIGRATOR_USER);
    }

    @Test
    void theLedgerMigratesBeforeTheOutbox() {
        assertThat(firstMigratedAt(LedgerConfiguration.HISTORY_TABLE))
                .isBeforeOrEqualTo(firstMigratedAt("outbox_schema_history"));
    }

    @Test
    void theAppRoleOwnsNoTables() {
        Integer owned =
                jdbc.queryForObject(
                        "SELECT count(*) FROM pg_tables WHERE tableowner = current_user",
                        Integer.class);
        assertThat(owned).isZero();
    }

    @Test
    void theAppRoleCannotCreateTablesInThePlumbSchema() {
        assertRefused(() -> jdbc.execute("CREATE TABLE plumb.probe (id int)"));
    }

    @Test
    void theAppRoleCannotCreateTablesInThePublicSchema() {
        assertRefused(() -> jdbc.execute("CREATE TABLE public.probe (id int)"));
    }

    @Test
    void theAppRoleHasNoRightsOnTablesItWasNotGranted() {
        assertRefused(() -> jdbc.queryForList("SELECT * FROM plumb." + LedgerConfiguration.HISTORY_TABLE));
    }

    /** Postgres's SQLSTATE for insufficient_privilege. */
    private static final String INSUFFICIENT_PRIVILEGE = "42501";

    /** Asserts that Postgres refused the statement for lack of privilege, not for any other reason. */
    private static void assertRefused(ThrowingCallable statement) {
        assertThatThrownBy(statement)
                .isInstanceOf(DataAccessException.class)
                .cause()
                .isInstanceOfSatisfying(
                        SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo(INSUFFICIENT_PRIVILEGE));
    }

    /** Read as the migration role: the app role has no rights on history tables. */
    private static Timestamp firstMigratedAt(String table) {
        try (Connection connection =
                        DriverManager.getConnection(
                                PlumbPostgres.jdbcUrl(),
                                PlumbPostgres.MIGRATOR_USER,
                                PlumbPostgres.MIGRATOR_PASSWORD);
                Statement statement = connection.createStatement();
                ResultSet result =
                        statement.executeQuery(
                                "SELECT min(installed_on) FROM plumb." + table + " WHERE success")) {
            result.next();
            return result.getTimestamp(1);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private String tableOwner(String table) {
        return jdbc.queryForObject(
                "SELECT tableowner FROM pg_tables WHERE schemaname = ? AND tablename = ?",
                String.class,
                PlumbPostgres.SCHEMA,
                table);
    }
}
