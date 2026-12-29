package io.duno.server.developer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically releases restore slots left behind by a crashed Duno process.
 * The service performs the PostgreSQL activity check and fails closed when it
 * cannot establish whether the restore process is still connected.
 */
@Component
public class PostgresRestoreReconciliationScheduler {
    private static final Logger log = LoggerFactory.getLogger(PostgresRestoreReconciliationScheduler.class);

    private final PostgresRestoreExecutionService restoreExecutionService;

    public PostgresRestoreReconciliationScheduler(PostgresRestoreExecutionService restoreExecutionService) {
        this.restoreExecutionService = restoreExecutionService;
    }

    @Scheduled(
            fixedDelayString = "${duno.backup.restore-reconciliation-interval-ms:60000}",
            initialDelayString = "${duno.backup.restore-reconciliation-initial-delay-ms:30000}"
    )
    public void reconcileAbandonedExecutions() {
        try {
            int recovered = restoreExecutionService.reconcileAbandonedExecutions();
            if (recovered > 0) {
                log.info("Recovered {} abandoned PostgreSQL restore execution(s)", recovered);
            }
        } catch (RuntimeException failure) {
            // A transient database/target connectivity failure must not stop future scheduled runs.
            log.warn("PostgreSQL restore reconciliation did not complete; active restore slots remain protected",
                    failure);
        }
    }
}
