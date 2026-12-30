package io.duno.server.developer;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.*;

class PostgresBackupScheduleSchedulerTest {

    @Test
    void successfulScheduledBackupResolvesPreviousOperationalAlert() {
        PostgresBackupExecutionService execution = mock(PostgresBackupExecutionService.class);
        BackupOperationalAlertService alerts = mock(BackupOperationalAlertService.class);
        PostgresBackupScheduleScheduler scheduler = new PostgresBackupScheduleScheduler(execution, alerts);

        assertDoesNotThrow(scheduler::runScheduledBackup);

        verify(execution).executeScheduledFullBackup();
        verify(alerts).resolve("BACKUP_SCHEDULED_EXECUTION_FAILED");
        verifyNoMoreInteractions(alerts);
    }

    @Test
    void failedScheduledBackupRaisesOperationalAlertAndDoesNotEscapeScheduler() {
        PostgresBackupExecutionService execution = mock(PostgresBackupExecutionService.class);
        BackupOperationalAlertService alerts = mock(BackupOperationalAlertService.class);
        when(execution.executeScheduledFullBackup()).thenThrow(new IllegalStateException("probe failure"));
        PostgresBackupScheduleScheduler scheduler = new PostgresBackupScheduleScheduler(execution, alerts);

        assertDoesNotThrow(scheduler::runScheduledBackup);

        verify(alerts).observe(eq("BACKUP_SCHEDULED_EXECUTION_FAILED"), eq("WARNING"), anyString());
        verify(alerts, never()).resolve(anyString());
    }

    @Test
    void alertPersistenceFailureDoesNotStopFutureCronOccurrences() {
        PostgresBackupExecutionService execution = mock(PostgresBackupExecutionService.class);
        BackupOperationalAlertService alerts = mock(BackupOperationalAlertService.class);
        when(execution.executeScheduledFullBackup()).thenThrow(new IllegalStateException("backup failure"));
        doThrow(new IllegalStateException("alert storage unavailable"))
                .when(alerts).observe(eq("BACKUP_SCHEDULED_EXECUTION_FAILED"), eq("WARNING"), anyString());
        PostgresBackupScheduleScheduler scheduler = new PostgresBackupScheduleScheduler(execution, alerts);

        assertDoesNotThrow(scheduler::runScheduledBackup);
    }
}
