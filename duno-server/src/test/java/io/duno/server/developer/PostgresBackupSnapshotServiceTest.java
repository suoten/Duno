package io.duno.server.developer;

import org.junit.jupiter.api.Test;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PostgresBackupSnapshotServiceTest {
    @Test
    void exportsSnapshotAndCapturesRequiredTableCountsWithoutClosingUntilDumpCompletes() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet snapshotRows = mock(ResultSet.class);
        ResultSet countRows = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenAnswer(call ->
                call.getArgument(0, String.class).contains("pg_export_snapshot") ? snapshotRows : countRows);
        when(snapshotRows.next()).thenReturn(true);
        when(snapshotRows.getString(1)).thenReturn("00000003-0000001B-1");
        when(snapshotRows.getTimestamp(2)).thenReturn(Timestamp.from(Instant.parse("2026-12-29T00:00:00Z")));
        when(snapshotRows.getString(3)).thenReturn("35");
        when(countRows.next()).thenReturn(true);
        when(countRows.getLong(1)).thenReturn(4L);

        PostgresTableDigestService tableDigests = mock(PostgresTableDigestService.class);
        when(tableDigests.digest(eq(connection), anyString())).thenAnswer(call ->
                new PostgresTableDigestService.TableDigest(4L, "a".repeat(64)));
        var session = new PostgresBackupSnapshotService(dataSource, tableDigests).capture("duno-backup-42");
        assertEquals("00000003-0000001B-1", session.snapshotId());
        assertEquals(Instant.parse("2026-12-29T00:00:00Z"), session.capturedAt());
        assertTrue(session.age().toMillis() >= 0);
        assertTrue(session.manifestJson().contains("\"formatVersion\":3"));
        assertTrue(session.manifestJson().contains("\"migrationVersion\":\"35\""));
        assertTrue(session.manifestJson().contains("\"tableRowSha256\""));
        verify(statement).execute("SET LOCAL application_name = 'duno-backup-42'");
        verify(statement).execute(contains("idle_in_transaction_session_timeout"));
        verify(tableDigests).normalizeSession(connection);
        verify(tableDigests, times(PostgresRestoreValidationService.SNAPSHOT_TABLES.size()))
                .digest(eq(connection), anyString());
        assertTrue(session.manifestJson().contains("\"duno_user\":4"));
        assertTrue(session.manifestJson().contains("\"duno_restore_rehearsal\":4"));
        assertTrue(session.manifestJson().contains("\"duno_backup_operational_alert\":4"));
        assertTrue(session.manifestJson().contains("\"duno_backup_operational_alert_escalation\":4"));
        assertTrue(session.manifestJson().contains("\"duno_user_notification\":4"));
        verify(connection).setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        verify(connection).setReadOnly(true);
        verify(connection).setAutoCommit(false);
        verify(connection, never()).close();

        session.close();
        verify(connection).rollback();
        verify(connection).close();
        verify(statement).executeQuery(contains("pg_export_snapshot"));
    }

    @Test
    void rejectsUnsafeApplicationNamesBeforeOpeningDatabaseConnection() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        var service = new PostgresBackupSnapshotService(dataSource, mock(PostgresTableDigestService.class));
        assertThrows(IllegalArgumentException.class, () -> service.capture("duno-backup-1'; DROP DATABASE duno"));
        verifyNoInteractions(dataSource);
    }

    @Test
    void rejectsUnsafeSnapshotIdleTimeoutBeforeOpeningDatabaseConnection() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        PostgresTableDigestService digests = mock(PostgresTableDigestService.class);
        PostgresBackupSnapshotService service = new PostgresBackupSnapshotService(dataSource, digests);
        var field = PostgresBackupSnapshotService.class.getDeclaredField("snapshotMaxIdle");
        field.setAccessible(true);
        field.set(service, java.time.Duration.ofSeconds(30));
        assertThrows(IllegalStateException.class, service::capture);
        verifyNoInteractions(dataSource, digests);
    }
    @Test
    void acceptsSnapshotIdleTimeoutExactlyAtExecutionTimeoutPlusFiveMinuteMargin() throws Exception {
        var service = snapshotServiceWithIdleTimeout(java.time.Duration.ofMinutes(24));
        assertDoesNotThrow(() -> service.validateForBackupTimeout(java.time.Duration.ofMinutes(19)));
    }

    @Test
    void rejectsSnapshotIdleTimeoutOneSecondBelowRequiredMargin() throws Exception {
        var service = snapshotServiceWithIdleTimeout(java.time.Duration.ofMinutes(23).plusSeconds(59));
        var error = assertThrows(IllegalStateException.class,
                () -> service.validateForBackupTimeout(java.time.Duration.ofMinutes(19)));
        assertTrue(error.getMessage().contains("at least PT5M"));
    }

    @Test
    void rejectsNullZeroAndNegativeBackupExecutionTimeouts() throws Exception {
        var service = snapshotServiceWithIdleTimeout(java.time.Duration.ofHours(1));
        assertThrows(IllegalStateException.class, () -> service.validateForBackupTimeout(null));
        assertThrows(IllegalStateException.class,
                () -> service.validateForBackupTimeout(java.time.Duration.ZERO));
        assertThrows(IllegalStateException.class,
                () -> service.validateForBackupTimeout(java.time.Duration.ofSeconds(-1)));
    }

    @Test
    void rejectsBackupExecutionTimeoutWhenAddingSafetyMarginOverflows() throws Exception {
        var service = snapshotServiceWithIdleTimeout(java.time.Duration.ofHours(24));
        assertThrows(IllegalStateException.class,
                () -> service.validateForBackupTimeout(java.time.Duration.ofSeconds(Long.MAX_VALUE)));
    }

    private static PostgresBackupSnapshotService snapshotServiceWithIdleTimeout(java.time.Duration idle)
            throws Exception {
        var service = new PostgresBackupSnapshotService(mock(DataSource.class),
                mock(PostgresTableDigestService.class));
        var field = PostgresBackupSnapshotService.class.getDeclaredField("snapshotMaxIdle");
        field.setAccessible(true);
        field.set(service, idle);
        return service;
    }

    @Test
    void rejectsSnapshotIdleTimeoutOutsideSupportedBounds() throws Exception {
        for (var invalid : new java.time.Duration[] {
                java.time.Duration.ofSeconds(30),
                java.time.Duration.ofHours(24).plusSeconds(1), null }) {
            var service = snapshotServiceWithIdleTimeout(invalid);
            assertThrows(IllegalStateException.class,
                    () -> service.validateForBackupTimeout(java.time.Duration.ofSeconds(1)));
        }
    }

    @Test
    void rejectsBackupTimeoutThatCannotFitInsideMaximumSnapshotIdleWindow() throws Exception {
        var service = snapshotServiceWithIdleTimeout(java.time.Duration.ofHours(24));
        var error = assertThrows(IllegalStateException.class,
                () -> service.validateForBackupTimeout(java.time.Duration.ofHours(24)));
        assertTrue(error.getMessage().contains("at least PT5M longer"));
    }

}
