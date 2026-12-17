package plumb.orchestrator;

import java.sql.SQLException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * Which failures are a stalled or unreachable Postgres: a Postgres safety timeout ({@code
 * lock_timeout} 2 s, {@code statement_timeout} 5 s, the 1 s pool wait) or a lost connection. Before
 * the PSP call, each fails the request with a retryable 503 (design doc section 10).
 */
final class DatabaseStalls {

    /** {@code lock_not_available}: {@code lock_timeout} ran out. */
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    /** {@code query_canceled}: {@code statement_timeout} ran out. */
    private static final String QUERY_CANCELED = "57014";

    private DatabaseStalls() {}

    static boolean isStall(RuntimeException e) {
        if (e instanceof TransientDataAccessException
                || e instanceof DataAccessResourceFailureException
                || e instanceof CannotCreateTransactionException) {
            return true;
        }
        // Spring leaves Postgres' timeout states uncategorized: read them off the driver's error.
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null) {
                String state = sql.getSQLState();
                return state.equals(LOCK_NOT_AVAILABLE)
                        || state.equals(QUERY_CANCELED)
                        // Connection exceptions and insufficient resources.
                        || state.startsWith("08")
                        || state.startsWith("53");
            }
        }
        return false;
    }
}
