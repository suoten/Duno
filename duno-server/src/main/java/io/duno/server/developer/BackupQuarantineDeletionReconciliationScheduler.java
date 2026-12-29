package io.duno.server.developer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Reconciles interrupted physical deletion attempts. The service uses a PostgreSQL
 * session advisory lock so a live deletion worker is never mistaken for an abandoned one.
 */
@Component
public class BackupQuarantineDeletionReconciliationScheduler {
    private static final Logger log = LoggerFactory.getLogger(BackupQuarantineDeletionReconciliationScheduler.class);
    private final BackupQuarantineDeletionExecutionService deletionExecutionService;

    public BackupQuarantineDeletionReconciliationScheduler(
            BackupQuarantineDeletionExecutionService deletionExecutionService) {
        this.deletionExecutionService = deletionExecutionService;
    }

    @Scheduled(
            fixedDelayString = "${duno.backup.quarantine-deletion-reconciliation-interval-ms:60000}",
            initialDelayString = "${duno.backup.quarantine-deletion-reconciliation-initial-delay-ms:30000}"
    )
    public void reconcileAbandonedExecutions() {
        try {
            int recovered = deletionExecutionService.reconcileAbandonedExecutions();
            if (recovered > 0) {
                log.warn("Marked {} interrupted quarantine deletion execution(s) for manual review", recovered);
            }
        } catch (RuntimeException failure) {
            log.warn("Quarantine deletion reconciliation failed; unresolved deletion attempts remain protected",
                    failure);
        }
    }
}
