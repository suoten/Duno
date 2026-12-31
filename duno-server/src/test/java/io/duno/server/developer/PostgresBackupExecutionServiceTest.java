package io.duno.server.developer;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
class PostgresBackupExecutionServiceTest {

 @Test void executionHistoryUsesActorDepartmentDataScope() {
  when(dataScopes.currentUserScope()).thenReturn(new UserDataScopeService.UserScope(7L, 20L, false, false, true));
  PostgresBackupExecutionService service = serviceForReconciliation();
  doReturn(java.util.List.of()).when(jdbc).query(anyString(),
    any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
  service.listExecutions(20);
  org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
  org.mockito.ArgumentCaptor<Object[]> args = org.mockito.ArgumentCaptor.forClass(Object[].class);
  verify(jdbc).query(sql.capture(), any(org.springframework.jdbc.core.RowMapper.class), args.capture());
  Object[] actualArgs = args.getValue();
  if (actualArgs.length == 1 && actualArgs[0] instanceof Object[] nested) actualArgs = nested;
  assertArrayEquals(new Object[]{20L, false, 7L, false, 20L, true, 20}, actualArgs);
  assertTrue(sql.getValue().contains("e.started_by = ?"));
  assertTrue(sql.getValue().contains("actor_user.department_id IN (SELECT id FROM actor_department_tree)"));
 }

 @Test void executionHistoryCalculatesHeartbeatAgeOnlyForRunningRows() {
  when(dataScopes.currentUserScope()).thenReturn(new UserDataScopeService.UserScope(7L, 20L, false, false, true));
  PostgresBackupExecutionService service = new PostgresBackupExecutionService(jdbc, artifacts, snapshots, authorization, dataScopes,
    root.toString(), "pg_dump", "jdbc:postgresql://localhost:5432/duno", "duno", "secret",
    1024, Duration.ofMinutes(10));
  doReturn(java.util.List.of()).when(jdbc).query(anyString(),
    any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
  service.listExecutions(20);
  org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
  org.mockito.ArgumentCaptor<Object[]> args = org.mockito.ArgumentCaptor.forClass(Object[].class);
  verify(jdbc).query(sql.capture(), any(org.springframework.jdbc.core.RowMapper.class), args.capture());
  Object[] actualArgs = args.getValue();
  if (actualArgs.length == 1 && actualArgs[0] instanceof Object[] nested) actualArgs = nested;
  assertArrayEquals(new Object[]{20L, false, 7L, false, 20L, true, 20}, actualArgs);
  assertTrue(sql.getValue().contains("CASE WHEN e.status = 'RUNNING'"));
  assertTrue(sql.getValue().contains("AS heartbeat_age_ms"));
  assertTrue(sql.getValue().contains("ELSE NULL END"));
 }

 @Test void assignsStablePostgresApplicationNamesToBackupExecutions() {
  assertEquals("duno-backup-1", PostgresBackupExecutionService.backupApplicationName(1));
  assertEquals("duno-backup-987654", PostgresBackupExecutionService.backupApplicationName(987654));
  assertThrows(IllegalArgumentException.class, () -> PostgresBackupExecutionService.backupApplicationName(0));
 }
 @TempDir Path root;
 JdbcTemplate jdbc = mock(JdbcTemplate.class);
 BackupArtifactService artifacts = mock(BackupArtifactService.class);
 PostgresBackupSnapshotService snapshots = mock(PostgresBackupSnapshotService.class);
 PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
 UserDataScopeService dataScopes = mock(UserDataScopeService.class);
 @AfterEach void clearContext() { SecurityContextHolder.clearContext(); }

 @Test void keepsStaleExecutionWhenItsPgDumpOrSnapshotConnectionIsStillActive() {
  PostgresBackupExecutionService service = serviceForReconciliation();
  mockStaleExecution(11L);
  when(jdbc.queryForObject(contains("pg_stat_activity"), eq(Boolean.class), eq("duno-backup-11")))
    .thenReturn(true);
  assertEquals(0, service.reconcileAbandonedExecutions());
  verify(jdbc, never()).update(contains("SET status = 'FAILED'"), anyLong());
 }

 @Test void reclaimsStaleExecutionOnlyAfterPostgresConfirmsNoMatchingConnection() {
  PostgresBackupExecutionService service = serviceForReconciliation();
  mockStaleExecution(11L);
  when(jdbc.queryForObject(contains("pg_stat_activity"), eq(Boolean.class), eq("duno-backup-11")))
    .thenReturn(false);
  when(jdbc.update(contains("SET status = 'FAILED'"), eq(11L), anyLong())).thenReturn(1);
  assertEquals(1, service.reconcileAbandonedExecutions());
  verify(jdbc).update(contains("SET status = 'FAILED'"), eq(11L), anyLong());
 }

 @Test void doesNotReclaimWhenHeartbeatWasRefreshedAfterStaleCandidateScan() {
  PostgresBackupExecutionService service = serviceForReconciliation();
  mockStaleExecution(11L);
  when(jdbc.queryForObject(contains("pg_stat_activity"), eq(Boolean.class), eq("duno-backup-11")))
    .thenReturn(false);
  when(jdbc.update(contains("last_heartbeat_at < CURRENT_TIMESTAMP"), eq(11L), anyLong())).thenReturn(0);
  assertEquals(0, service.reconcileAbandonedExecutions());
  verify(jdbc).update(contains("last_heartbeat_at < CURRENT_TIMESTAMP"), eq(11L), anyLong());
 }

 @Test void failsClosedAndDoesNotReclaimWhenPostgresActivityCannotBeInspected() {
  PostgresBackupExecutionService service = serviceForReconciliation();
  mockStaleExecution(11L);
  when(jdbc.queryForObject(contains("pg_stat_activity"), eq(Boolean.class), eq("duno-backup-11")))
    .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("database unavailable"));
  assertThrows(IllegalStateException.class, service::reconcileAbandonedExecutions);
  verify(jdbc, never()).update(contains("SET status = 'FAILED'"), anyLong());
 }

 @Test void rejectsInvalidTimeoutWhenReconcilingStaleExecutions() {
  PostgresBackupExecutionService service = new PostgresBackupExecutionService(jdbc, artifacts, snapshots, authorization, dataScopes,
    root.toString(), "pg_dump", "jdbc:postgresql://localhost:5432/duno", "duno", "secret",
    1024, Duration.ZERO);
  assertThrows(IllegalStateException.class, service::reconcileAbandonedExecutions);
  verify(jdbc, never()).query(contains("FROM duno_backup_execution"), any(org.springframework.jdbc.core.RowMapper.class), any());
 }

 private void mockStaleExecution(long id) {
  doReturn(java.util.List.of(id)).when(jdbc).query(
    contains("FROM duno_backup_execution"), any(org.springframework.jdbc.core.RowMapper.class), any());
 }

 private PostgresBackupExecutionService serviceForReconciliation() {
  return new PostgresBackupExecutionService(jdbc, artifacts, snapshots, authorization, dataScopes,
    root.toString(), "pg_dump", "jdbc:postgresql://localhost:5432/duno", "duno", "secret",
    1024, Duration.ofMinutes(10));
 }

 @Test void rejectsSnapshotTimeoutThatCannotCoverBackupExecutionBeforeCreatingExecution() throws Exception {
  var snapshotService = new PostgresBackupSnapshotService(mock(javax.sql.DataSource.class),
    mock(PostgresTableDigestService.class));
  var field = PostgresBackupSnapshotService.class.getDeclaredField("snapshotMaxIdle");
  field.setAccessible(true);
  field.set(snapshotService, Duration.ofMinutes(14));
  PostgresBackupExecutionService service = new PostgresBackupExecutionService(jdbc, artifacts, snapshotService, authorization, dataScopes,
    root.toString(), "pg_dump", "jdbc:postgresql://localhost:5432/duno", "duno", "secret",
    1024, Duration.ofMinutes(10));
  assertThrows(IllegalStateException.class, service::executeFullBackup);
  verifyNoInteractions(jdbc, artifacts);
 }
 @Test void executesPgDumpAndRegistersItsDigest() throws Exception {
  assumeTrue(System.getProperty("os.name").toLowerCase().contains("linux"));
  Path executable = root.resolve("fake-pg-dump");
  Files.writeString(executable, "#!/bin/sh\nfor arg do case \"$arg\" in --file=*) output=\"${arg#--file=}\";; esac; done\nprintf 'dump-content' > \"$output\"\n");
  assertTrue(executable.toFile().setExecutable(true));
  SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated("operator", "n/a", java.util.List.of()));
  when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator"))).thenReturn(7L);
  when(jdbc.queryForObject(contains("INSERT INTO duno_backup_execution"), eq(Long.class), eq(7L))).thenReturn(11L);
  BackupArtifactService.BackupArtifact artifact = new BackupArtifactService.BackupArtifact(
    3, "local://backup.dump", "x", 12, "FULL", "REGISTERED", 7, java.time.Instant.EPOCH, null, null, null, null);
  when(snapshots.capture(anyString())).thenReturn(new PostgresBackupSnapshotService.SnapshotSession(null,
    "00000003-0000001B-1", java.time.Instant.parse("2026-12-29T00:00:00Z"), """
    {"formatVersion":1,"capturedAt":"2026-12-29T00:00:00Z","migrationVersion":"35","tableRowCounts":{}}
    """));
  when(artifacts.register(anyString(), anyString(), anyLong(), eq("FULL"), anyString())).thenReturn(artifact);
  when(jdbc.update(contains("SET progress_stage = ?"), any(), anyLong())).thenReturn(1);
  when(jdbc.update(contains("SET status = 'SUCCEEDED'"), anyLong(), anyLong())).thenReturn(1);
  PostgresBackupExecutionService service = new PostgresBackupExecutionService(jdbc, artifacts, snapshots, authorization, dataScopes,
    root.toString(), executable.toString(), "jdbc:postgresql://localhost:5432/duno", "duno", "secret",
    1024, Duration.ofSeconds(10));
  var result = service.executeFullBackup();
  verify(snapshots).capture("duno-backup-11");
  assertEquals(11L, result.executionId());
  assertEquals("SUCCEEDED", result.status());
  verify(artifacts).register(startsWith("local://"), eq("7da5f6510209e68f452c3a50841c854fdc8e2c945287d03fa0fd1e602c35d7d5"),
    anyLong(), eq("FULL"), anyString());
  verify(jdbc).update(contains("SET progress_stage = ?"), eq("PREPARING"), eq(11L));
  verify(jdbc).update(contains("SET progress_stage = ?"), eq("SNAPSHOTTING"), eq(11L));
  verify(jdbc).update(contains("SET progress_stage = ?"), eq("DUMPING"), eq(11L));
  verify(jdbc).update(contains("SET progress_stage = ?"), eq("FINALIZING"), eq(11L));
  verify(jdbc).update(contains("SET status = 'SUCCEEDED'"), eq(3L), eq(11L));
  try (var files = Files.list(root)) { assertEquals(2, files.count()); }
 }
 @Test void recordsFailureWhenPgDumpReturnsNonZero() throws Exception {
  assumeTrue(System.getProperty("os.name").toLowerCase().contains("linux"));
  Path executable = root.resolve("fake-pg-dump-failure");
  Files.writeString(executable, "#!/bin/sh\nexit 9\n");
  assertTrue(executable.toFile().setExecutable(true));
  SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated("operator", "n/a", java.util.List.of()));
  when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator"))).thenReturn(7L);
  when(jdbc.queryForObject(contains("INSERT INTO duno_backup_execution"), eq(Long.class), eq(7L))).thenReturn(12L);
  when(snapshots.capture(anyString())).thenReturn(new PostgresBackupSnapshotService.SnapshotSession(null,
    "00000003-0000001B-1", java.time.Instant.parse("2026-12-29T00:00:00Z"), """
    {"formatVersion":1,"capturedAt":"2026-12-29T00:00:00Z","migrationVersion":"35","tableRowCounts":{}}
    """));
  when(jdbc.update(contains("SET progress_stage = ?"), any(), anyLong())).thenReturn(1);
  when(jdbc.update(contains("SET status = 'FAILED'"), anyString(), anyLong())).thenReturn(1);
  PostgresBackupExecutionService service = new PostgresBackupExecutionService(jdbc, artifacts, snapshots, authorization, dataScopes,
    root.toString(), executable.toString(), "jdbc:postgresql://localhost:5432/duno", "duno", "secret",
    1024, Duration.ofSeconds(10));
  assertThrows(IllegalStateException.class, service::executeFullBackup);
  verify(snapshots).capture("duno-backup-12");
  verify(jdbc).update(contains("SET status = 'FAILED', progress_stage = 'FAILED'"), anyString(), eq(12L));
  verifyNoInteractions(artifacts);
  try (var files = Files.list(root)) { var remaining = files.toList(); assertEquals(1, remaining.size()); assertEquals(executable, remaining.get(0)); }
 }
}