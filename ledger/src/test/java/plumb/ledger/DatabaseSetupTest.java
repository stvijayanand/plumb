package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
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
    static class TestApplication {}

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
        assertThat(tableOwner("flyway_schema_history")).isEqualTo(PlumbPostgres.MIGRATOR_USER);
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
        assertRefused(() -> jdbc.queryForList("SELECT * FROM plumb.flyway_schema_history"));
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

    private String tableOwner(String table) {
        return jdbc.queryForObject(
                "SELECT tableowner FROM pg_tables WHERE schemaname = ? AND tablename = ?",
                String.class,
                PlumbPostgres.SCHEMA,
                table);
    }
}
