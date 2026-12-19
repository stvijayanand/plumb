package plumb.orchestrator;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;
import plumb.testsupport.PlumbPostgres;

/**
 * A Postgres stall, for tests: a row lock held by a connection of its own, outside the
 * orchestrator, so the orchestrator's statements that need the row wait on it until they time out.
 * It stands in for a stalled database without stopping the container every test class shares.
 */
final class DatabaseStall {

    private final Connection connection;

    private DatabaseStall(Connection connection) {
        this.connection = connection;
    }

    /** Locks the merchant's row: anything inserted for the merchant waits. */
    static DatabaseStall onMerchant(String merchantId) {
        return lock("SELECT 1 FROM plumb.merchant WHERE id = ? FOR UPDATE", merchantId);
    }

    /** Locks the payment's row: any change to the payment waits. */
    static DatabaseStall onPayment(Object paymentId) {
        return lock("SELECT 1 FROM plumb.payment WHERE id = ? FOR UPDATE", paymentId);
    }

    /** Locks the row of the payment the attempt belongs to: any change to the payment waits. */
    static DatabaseStall onPaymentOfAttempt(String attemptId) {
        return lock(
                "SELECT 1 FROM plumb.payment WHERE id = (SELECT payment_id FROM plumb.attempt WHERE id = ?) FOR UPDATE",
                UUID.fromString(attemptId));
    }

    private static DatabaseStall lock(String sql, Object id) {
        try {
            Connection connection =
                    DriverManager.getConnection(
                            PlumbPostgres.jdbcUrl(),
                            PlumbPostgres.MIGRATOR_USER,
                            PlumbPostgres.MIGRATOR_PASSWORD);
            connection.setAutoCommit(false);
            try (PreparedStatement lock = connection.prepareStatement(sql)) {
                lock.setObject(1, id);
                lock.executeQuery().close();
            }
            return new DatabaseStall(connection);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Ends the stall: the lock is released. */
    void end() {
        try (connection) {
            connection.rollback();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
