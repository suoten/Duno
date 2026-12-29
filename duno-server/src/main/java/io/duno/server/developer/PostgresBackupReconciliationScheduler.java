package io.duno.server.developer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Periodically reclaims backup executions left behind by crashed Duno processes. */
@Component
public class PostgresBackupReconciliationScheduler {
    private static final Logger log = LoggerFactory.getLogger(PostgresBackupReconciliationScheduler.class);
    private final PostgresBackupExecutionService backupExecutionService;

    public PostgresBackupReconciliationScheduler(PostgresBackupExecutionService backupExecutionService) {
        this.backupExecutionService = backupExecutionService;
    }

    @Scheduled(
            fixedDelayString = "${duno.backup.reconciliation-interval-ms:60000}",
            initialDelayString = "${duno.backup.reconciliation-initial-delay-ms:30000}"
    )
    public void reconcileAbandonedExecutions() {
        try {
            int recovered = backupExecutionService.reconcileAbandonedExecutions();
            if (recovered > 0) log.info("Recovered {} abandoned PostgreSQL backup execution(s)", recovered);
        } catch (RuntimeException failure) {
            // Fail closed: a failed activity check must never release a backup execution slot.
            log.warn("PostgreSQL backup reconciliation did not complete; backup execution state remains protected",
                    failure);
        }
    }
}
