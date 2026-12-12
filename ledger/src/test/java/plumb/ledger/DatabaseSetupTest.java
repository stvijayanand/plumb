package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        assertThatThrownBy(() -> jdbc.execute("CREATE TABLE plumb.probe (id int)"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("permission denied");
    }

    @Test
    void theAppRoleCannotCreateTablesInThePublicSchema() {
        assertThatThrownBy(() -> jdbc.execute("CREATE TABLE public.probe (id int)"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("permission denied");
    }

    @Test
    void theAppRoleHasNoRightsOnTablesItWasNotGranted() {
        assertThatThrownBy(() -> jdbc.queryForList("SELECT * FROM plumb.flyway_schema_history"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("permission denied");
    }

    private String tableOwner(String table) {
        return jdbc.queryForObject(
                "SELECT tableowner FROM pg_tables WHERE schemaname = ? AND tablename = ?",
                String.class,
                PlumbPostgres.SCHEMA,
                table);
    }
}
