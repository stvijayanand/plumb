package plumb.outbox;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;

/**
 * A module's own Flyway migrations, for a module that an application imports (the ledger, the
 * outbox): each has its own folder and history table, runs with the application's Flyway
 * settings, and runs before the application's own migrations (#93). Here because every Java
 * module depends on the outbox.
 */
public final class ModuleMigrations {

    private ModuleMigrations() {}

    /** Runs the migrations under {@code location}, recorded in their own {@code historyTable}. */
    public static void migrate(Flyway application, String location, String historyTable) {
        Flyway.configure()
                .configuration(application.getConfiguration())
                .locations(location)
                .table(historyTable)
                // Not the application's target: that names its own versions.
                .target("latest")
                // The schema may already hold other modules' tables.
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate();
    }

    /**
     * Makes the bean {@code migrations} run before the beans {@code later} and before the
     * application's own migrations: they depend on it, ahead of anything they depended on already,
     * since Spring creates a bean's dependencies in the order they are listed.
     */
    public static BeanFactoryPostProcessor runBefore(String migrations, String... later) {
        return beans -> {
            List<String> dependents = new ArrayList<>(Arrays.asList(later));
            dependents.addAll(
                    Arrays.asList(
                            beans.getBeanNamesForType(FlywayMigrationInitializer.class, true, false)));
            for (String dependent : dependents) {
                dependFirst(beans.getBeanDefinition(dependent), migrations);
            }
        };
    }

    private static void dependFirst(BeanDefinition bean, String first) {
        String[] dependsOn = bean.getDependsOn() == null ? new String[0] : bean.getDependsOn();
        if (!Arrays.asList(dependsOn).contains(first)) {
            bean.setDependsOn(
                    Stream.concat(Stream.of(first), Arrays.stream(dependsOn)).toArray(String[]::new));
        }
    }
}
