package io.duno.server.developer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Reconciles interrupted physical deletion attempts. The service uses a PostgreSQL
 * session advisory lock so a live deletion worker is never mistaken for an abandoned one.
 */
@Component
public class BackupQuarantineDeletionReconciliationScheduler {
    private static final Logger log = LoggerFactory.getLogger(BackupQuarantineDeletionReconciliationScheduler.class);
    private final BackupQuarantineDeletionExecutionService deletionExecutionService;
    private final BackupOperationalAlertService operationalAlerts;

    public BackupQuarantineDeletionReconciliationScheduler(
            BackupQuarantineDeletionExecutionService deletionExecutionService,
            BackupOperationalAlertService operationalAlerts) {
        this.deletionExecutionService = deletionExecutionService;
        this.operationalAlerts = operationalAlerts;
    }

    @Scheduled(
            fixedDelayString = "${duno.backup.quarantine-deletion-reconciliation-interval-ms:60000}",
            initialDelayString = "${duno.backup.quarantine-deletion-reconciliation-initial-delay-ms:30000}"
    )
    public void reconcileAbandonedExecutions() {
        long startedNanos = System.nanoTime();
        try {
            BackupQuarantineDeletionExecutionService.ReconciliationReport report =
                    deletionExecutionService.reconcileAbandonedExecutionsWithReport();
            String outcome = report.failedExecutions() > 0 || report.stagedFileCleanup().failures() > 0
                    ? "DEGRADED" : "SUCCESS";
            deletionExecutionService.recordReconciliationRun(report,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos), outcome, null);
            synchronizeAlerts(report, deletionExecutionService.stagedFileInventoryForReconciliation());
            if (report.staleCandidates() > 0 || report.stagedFileCleanup().scanned() > 0
                    || report.pendingExecutions() > 0 || report.stagedFileCleanup().failures() > 0) {
                log.info("Quarantine deletion reconciliation: staleCandidates={}, recovered={}, skipped={}, "
                                + "failures={}, stagedScanned={}, stagedDeleted={}, stagedPreserved={}, "
                                + "stagedCleanupFailures={}, pendingExecutions={}, oldestPendingHeartbeat={}",
                        report.staleCandidates(), report.recoveredExecutions(), report.skippedExecutions(),
                        report.failedExecutions(), report.stagedFileCleanup().scanned(),
                        report.stagedFileCleanup().deleted(), report.stagedFileCleanup().preserved(),
                        report.stagedFileCleanup().failures(), report.pendingExecutions(),
                        report.oldestPendingHeartbeat());
            }
        } catch (RuntimeException failure) {
            observeSafely("QUARANTINE_RECONCILIATION_FAILED", "CRITICAL",
                    "隔离删除自动巡检执行失败，未确认的删除任务继续保持保护状态");
            try {
                deletionExecutionService.recordReconciliationRun(null,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos),
                        "FAILED", "RECONCILIATION_FAILED");
            } catch (RuntimeException historyFailure) {
                log.warn("Could not persist failed quarantine deletion reconciliation history", historyFailure);
            }
            log.warn("Quarantine deletion reconciliation failed; unresolved deletion attempts remain protected",
                    failure);
        }
    }

    private void synchronizeAlerts(BackupQuarantineDeletionExecutionService.ReconciliationReport report,
            BackupQuarantineStagedFileCleaner.Inventory inventory) {
        resolveSafely("QUARANTINE_RECONCILIATION_FAILED");

        if (report.failedExecutions() > 0) {
            observeSafely("QUARANTINE_DELETION_EXECUTION_FAILED", "WARNING",
                    "隔离删除巡检发现 " + report.failedExecutions() + " 个失败执行，需要人工复核");
        } else {
            resolveSafely("QUARANTINE_DELETION_EXECUTION_FAILED");
        }

        if (report.stagedFileCleanup().failures() > 0) {
            observeSafely("QUARANTINE_STAGED_CLEANUP_FAILED", "WARNING",
                    "隔离暂存文件清理失败 " + report.stagedFileCleanup().failures() + " 次，后续巡检将重试");
        } else {
            resolveSafely("QUARANTINE_STAGED_CLEANUP_FAILED");
        }

        if (!inventory.available()) {
            observeSafely("QUARANTINE_STAGED_INVENTORY_UNAVAILABLE", "CRITICAL",
                    "隔离暂存目录当前不可检查，无法确认残留文件安全状态");
        } else {
            resolveSafely("QUARANTINE_STAGED_INVENTORY_UNAVAILABLE");
        }

        if (inventory.malformedEntries() > 0) {
            observeSafely("QUARANTINE_STAGED_MALFORMED_ENTRIES", "WARNING",
                    "隔离暂存目录存在 " + inventory.malformedEntries() + " 个无法识别的文件条目，已保留待人工检查");
        } else {
            resolveSafely("QUARANTINE_STAGED_MALFORMED_ENTRIES");
        }

        if (inventory.unsafeEntries() > 0) {
            observeSafely("QUARANTINE_STAGED_UNSAFE_ENTRIES", "CRITICAL",
                    "隔离暂存目录存在 " + inventory.unsafeEntries() + " 个不安全文件条目，已保留且不会自动删除");
        } else {
            resolveSafely("QUARANTINE_STAGED_UNSAFE_ENTRIES");
        }
    }

    private void observeSafely(String eventType, String severity, String summary) {
        try {
            operationalAlerts.observe(eventType, severity, summary);
        } catch (RuntimeException alertFailure) {
            log.warn("Could not persist quarantine operational alert; eventType={}", eventType, alertFailure);
        }
    }

    private void resolveSafely(String eventType) {
        try {
            operationalAlerts.resolve(eventType);
        } catch (RuntimeException alertFailure) {
            log.warn("Could not resolve quarantine operational alert; eventType={}", eventType, alertFailure);
        }
    }
}
