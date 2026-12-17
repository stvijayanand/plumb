package plumb.orchestrator;

import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The 7-day purge of API idempotency records (ADR 0007), on the wall clock (ADR 0015). A create
 * replayed after its record is gone is answered from the payment's permanent unique key instead:
 * 409 {@code idempotency_key_expired} with the payment id.
 */
@Component
class IdempotencyPurge implements SchedulingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyPurge.class);

    private final TransactionTemplate transactions;
    private final IdempotencyRecords records;
    private final OrchestratorProperties properties;

    IdempotencyPurge(
            TransactionTemplate transactions,
            IdempotencyRecords records,
            OrchestratorProperties properties) {
        this.transactions = transactions;
        this.records = records;
        this.properties = properties;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedDelayTask(
                () -> {
                    try {
                        purge(Instant.now());
                    } catch (RuntimeException e) {
                        log.error("Idempotency record purge failed; the next run carries on", e);
                    }
                },
                properties.idempotency().purgeInterval());
    }

    /** Deletes every record made more than 7 days before {@code now}: how many. */
    int purge(Instant now) {
        Integer purged = transactions.execute(status -> records.purge(now));
        log.info("Purged {} idempotency records older than {}", purged, IdempotencyRecords.RETENTION);
        return purged == null ? 0 : purged;
    }
}
