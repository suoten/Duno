package io.duno.server.developer;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PostgresBackupScheduleSchedulerTest {

    @Test
    void skipsWhenAnotherInstanceOwnsTheScheduleLock() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PostgresBackupExecutionService execution = mock(PostgresBackupExecutionService.class);
        BackupOperationalAlertService alerts = mock(BackupOperationalAlertService.class);
        Connection connection = mock(Connection.class);
        PreparedStatement lockStatement = mock(PreparedStatement.class);
        ResultSet lockRows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(lockStatement);
        when(lockStatement.executeQuery()).thenReturn(lockRows);
        when(lockRows.next()).thenReturn(true);
        when(lockRows.getBoolean(1)).thenReturn(false);
        when(jdbc.execute(any(ConnectionCallback.class))).thenAnswer(invocation ->
                ((ConnectionCallback<?>) invocation.getArgument(0)).doInConnection(connection));

        PostgresBackupScheduleScheduler scheduler = new PostgresBackupScheduleScheduler(jdbc, execution, alerts);
        assertDoesNotThrow(scheduler::runScheduledBackup);

        verify(execution, never()).executeScheduledFullBackup();
        verifyNoInteractions(alerts);
    }

    @Test
    void releasesDistributedLockAndRaisesAlertWhenExecutionFails() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PostgresBackupExecutionService execution = mock(PostgresBackupExecutionService.class);
        BackupOperationalAlertService alerts = mock(BackupOperationalAlertService.class);
        Connection connection = mock(Connection.class);
        PreparedStatement lockStatement = mock(PreparedStatement.class);
        PreparedStatement unlockStatement = mock(PreparedStatement.class);
        ResultSet lockRows = mock(ResultSet.class);
        ResultSet unlockRows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(lockStatement, unlockStatement);
        when(lockStatement.executeQuery()).thenReturn(lockRows);
        when(unlockStatement.executeQuery()).thenReturn(unlockRows);
        when(lockRows.next()).thenReturn(true);
        when(lockRows.getBoolean(1)).thenReturn(true);
        when(unlockRows.next()).thenReturn(true);
        when(jdbc.execute(any(ConnectionCallback.class))).thenAnswer(invocation ->
                ((ConnectionCallback<?>) invocation.getArgument(0)).doInConnection(connection));
        when(execution.executeScheduledFullBackup()).thenThrow(new IllegalStateException("probe failure"));

        PostgresBackupScheduleScheduler scheduler = new PostgresBackupScheduleScheduler(jdbc, execution, alerts);
        assertDoesNotThrow(scheduler::runScheduledBackup);

        verify(unlockStatement).executeQuery();
        verify(alerts).observe(eq("BACKUP_SCHEDULED_EXECUTION_FAILED"), eq("WARNING"), anyString());
        verify(alerts, never()).resolve(anyString());
    }

    @Test
    void alertPersistenceFailureDoesNotEscapeScheduledWorker() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PostgresBackupExecutionService execution = mock(PostgresBackupExecutionService.class);
        BackupOperationalAlertService alerts = mock(BackupOperationalAlertService.class);
        Connection connection = mock(Connection.class);
        PreparedStatement lockStatement = mock(PreparedStatement.class);
        PreparedStatement unlockStatement = mock(PreparedStatement.class);
        ResultSet lockRows = mock(ResultSet.class);
        ResultSet unlockRows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(lockStatement, unlockStatement);
        when(lockStatement.executeQuery()).thenReturn(lockRows);
        when(unlockStatement.executeQuery()).thenReturn(unlockRows);
        when(lockRows.next()).thenReturn(true);
        when(lockRows.getBoolean(1)).thenReturn(true);
        when(unlockRows.next()).thenReturn(true);
        when(jdbc.execute(any(ConnectionCallback.class))).thenAnswer(invocation ->
                ((ConnectionCallback<?>) invocation.getArgument(0)).doInConnection(connection));
        when(execution.executeScheduledFullBackup()).thenThrow(new IllegalStateException("backup failure"));
        doThrow(new IllegalStateException("alert storage unavailable"))
                .when(alerts).observe(eq("BACKUP_SCHEDULED_EXECUTION_FAILED"), eq("WARNING"), anyString());

        PostgresBackupScheduleScheduler scheduler = new PostgresBackupScheduleScheduler(jdbc, execution, alerts);
        assertDoesNotThrow(scheduler::runScheduledBackup);
        verify(unlockStatement).executeQuery();
    }
}
