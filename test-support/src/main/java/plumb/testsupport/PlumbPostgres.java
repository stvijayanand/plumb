package plumb.testsupport;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * One Postgres container per test JVM, set up with Plumb's role convention (see
 * {@code infra/postgres/init/01-roles.sql}): Flyway runs as {@link #MIGRATOR_USER}, which owns the
 * {@code plumb} schema, and the application connects as {@link #APP_USER}, which owns nothing, and
 * the outbox relay as {@link #RELAY_USER}.
 *
 * <p>In a Spring test:
 *
 * <pre>{@code
 * @DynamicPropertySource
 * static void postgres(DynamicPropertyRegistry registry) {
 *     PlumbPostgres.registerProperties(registry);
 * }
 * }</pre>
 *
 * <p>The container starts the first time this class is used and is shared by every test class in
 * the JVM; Testcontainers removes it when the JVM exits.
 */
public final class PlumbPostgres {

    /** Keep in step with the image in {@code compose.yaml}. */
    public static final String IMAGE = "postgres:18";

    public static final String DATABASE = "plumb";
    public static final String SCHEMA = "plumb";
    public static final String MIGRATOR_USER = "plumb_migrator";
    public static final String MIGRATOR_PASSWORD = "plumb_migrator";
    public static final String APP_USER = "plumb_app";
    public static final String APP_PASSWORD = "plumb_app";
    public static final String RELAY_USER = "plumb_relay";
    public static final String RELAY_PASSWORD = "plumb_relay";

    /** The container's superuser, for a test that acts as the database's operator. */
    public static final String SUPERUSER = "postgres";
    public static final String SUPERUSER_PASSWORD = "postgres";

    private static final String ROLES_SCRIPT = "postgres/init/01-roles.sql";

    private static final PostgreSQLContainer CONTAINER = start();

    private PlumbPostgres() {}

    private static PostgreSQLContainer start() {
        PostgreSQLContainer container =
                new PostgreSQLContainer(IMAGE)
                        .withDatabaseName(DATABASE)
                        .withUsername(SUPERUSER)
                        .withPassword(SUPERUSER_PASSWORD)
                        .withCopyFileToContainer(
                                MountableFile.forClasspathResource(ROLES_SCRIPT),
                                "/docker-entrypoint-initdb.d/01-roles.sql");
        container.start();
        return container;
    }

    /** The JDBC URL of the shared container's {@code plumb} database. */
    public static String jdbcUrl() {
        return CONTAINER.getJdbcUrl();
    }

    /**
     * Points Spring's data source at the container as the app role, Flyway at it as the migration
     * role, and the outbox relay's data source at it as the relay role.
     */
    public static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", PlumbPostgres::jdbcUrl);
        registry.add("spring.datasource.username", () -> APP_USER);
        registry.add("spring.datasource.password", () -> APP_PASSWORD);
        registry.add("plumb.outbox.relay.datasource.url", PlumbPostgres::jdbcUrl);
        registry.add("plumb.outbox.relay.datasource.username", () -> RELAY_USER);
        registry.add("plumb.outbox.relay.datasource.password", () -> RELAY_PASSWORD);
        registry.add("spring.flyway.url", PlumbPostgres::jdbcUrl);
        registry.add("spring.flyway.user", () -> MIGRATOR_USER);
        registry.add("spring.flyway.password", () -> MIGRATOR_PASSWORD);
        registry.add("spring.flyway.default-schema", () -> SCHEMA);
        registry.add("spring.flyway.schemas", () -> SCHEMA);
        registry.add("spring.flyway.create-schemas", () -> "false");
        // Imported modules (ledger, outbox) migrate first, each with its own history table, so
        // the application's own Flyway finds tables already there.
        registry.add("spring.flyway.baseline-on-migrate", () -> "true");
        registry.add("spring.flyway.baseline-version", () -> "0");
    }
}
