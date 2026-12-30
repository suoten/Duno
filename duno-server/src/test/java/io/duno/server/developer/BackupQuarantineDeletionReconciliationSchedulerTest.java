package io.duno.server.developer;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackupQuarantineDeletionReconciliationSchedulerTest {
    private final BackupQuarantineDeletionExecutionService executions =
            mock(BackupQuarantineDeletionExecutionService.class);
    private final BackupOperationalAlertService alerts = mock(BackupOperationalAlertService.class);
    private final BackupQuarantineDeletionReconciliationScheduler scheduler =
            new BackupQuarantineDeletionReconciliationScheduler(executions, alerts);

    @Test
    void healthyRunResolvesAllQuarantineAlerts() {
        when(executions.reconcileAbandonedExecutionsWithReport()).thenReturn(report(0, 0));
        when(executions.stagedFileInventoryForReconciliation())
                .thenReturn(new BackupQuarantineStagedFileCleaner.Inventory(true, 0, 0, 0, null, 0));

        scheduler.reconcileAbandonedExecutions();

        verify(executions).recordReconciliationRun(any(), anyLong(), eq("SUCCESS"), isNull());
        verify(alerts).resolve("QUARANTINE_RECONCILIATION_FAILED");
        verify(alerts).resolve("QUARANTINE_DELETION_EXECUTION_FAILED");
        verify(alerts).resolve("QUARANTINE_STAGED_CLEANUP_FAILED");
        verify(alerts).resolve("QUARANTINE_STAGED_INVENTORY_UNAVAILABLE");
        verify(alerts).resolve("QUARANTINE_STAGED_MALFORMED_ENTRIES");
        verify(alerts).resolve("QUARANTINE_STAGED_UNSAFE_ENTRIES");
        verify(alerts, never()).observe(anyString(), anyString(), anyString());
    }

    @Test
    void degradedRunOpensSeverityAppropriateAlerts() {
        when(executions.reconcileAbandonedExecutionsWithReport()).thenReturn(report(2, 1));
        when(executions.stagedFileInventoryForReconciliation())
                .thenReturn(new BackupQuarantineStagedFileCleaner.Inventory(true, 3, 1, 1,
                        Instant.now().minusSeconds(600), 600_000));

        scheduler.reconcileAbandonedExecutions();

        verify(executions).recordReconciliationRun(any(), anyLong(), eq("DEGRADED"), isNull());
        verify(alerts).observe(eq("QUARANTINE_DELETION_EXECUTION_FAILED"), eq("WARNING"), contains("2 个失败"));
        verify(alerts).observe(eq("QUARANTINE_STAGED_CLEANUP_FAILED"), eq("WARNING"), contains("清理失败 1 次"));
        verify(alerts).observe(eq("QUARANTINE_STAGED_MALFORMED_ENTRIES"), eq("WARNING"), contains("1 个"));
        verify(alerts).observe(eq("QUARANTINE_STAGED_UNSAFE_ENTRIES"), eq("CRITICAL"), contains("1 个"));
    }

    @Test
    void unavailableStagingInventoryRaisesCriticalAlert() {
        when(executions.reconcileAbandonedExecutionsWithReport()).thenReturn(report(0, 0));
        when(executions.stagedFileInventoryForReconciliation())
                .thenReturn(new BackupQuarantineStagedFileCleaner.Inventory(false, 0, 0, 0, null, 0));

        scheduler.reconcileAbandonedExecutions();

        verify(alerts).observe(eq("QUARANTINE_STAGED_INVENTORY_UNAVAILABLE"),
                eq("CRITICAL"), contains("不可检查"));
    }

    @Test
    void reconciliationFailureOpensCriticalAlertAndPersistsFailureHistory() {
        when(executions.reconcileAbandonedExecutionsWithReport())
                .thenThrow(new IllegalStateException("database unavailable"));

        scheduler.reconcileAbandonedExecutions();

        verify(alerts).observe(eq("QUARANTINE_RECONCILIATION_FAILED"),
                eq("CRITICAL"), contains("自动巡检执行失败"));
        verify(executions).recordReconciliationRun(isNull(), anyLong(), eq("FAILED"),
                eq("RECONCILIATION_FAILED"));
        verify(executions, never()).stagedFileInventoryForReconciliation();
    }

    private BackupQuarantineDeletionExecutionService.ReconciliationReport report(
            int failedExecutions, int cleanupFailures) {
        return new BackupQuarantineDeletionExecutionService.ReconciliationReport(
                failedExecutions, 0, 0, failedExecutions,
                new BackupQuarantineStagedFileCleaner.CleanupResult(2, 1, 1, cleanupFailures),
                0, null);
    }
}
