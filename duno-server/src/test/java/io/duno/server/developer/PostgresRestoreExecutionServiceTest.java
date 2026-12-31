package io.duno.server.developer;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class PostgresRestoreExecutionServiceTest {
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);

    @Test void restoreHistoryUsesActorDepartmentDataScope() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        PostgresRestoreExecutionService service = new PostgresRestoreExecutionService(
                jdbc, authorization, dataScopes, mock(PostgresRestoreValidationService.class),
                "", "pg_restore", "", "", "", "app", "app-secret", Duration.ofMinutes(10), 1024);
        doReturn(java.util.List.of()).when(jdbc).query(anyString(),
                any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
        service.list(20);
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<Object[]> args = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).query(sql.capture(), any(org.springframework.jdbc.core.RowMapper.class), args.capture());
        Object[] actualArgs = args.getValue();
        if (actualArgs.length == 1 && actualArgs[0] instanceof Object[] nested) actualArgs = nested;
        assertArrayEquals(new Object[]{20L, false, 7L, false, 20L, true, 20}, actualArgs);
        assertTrue(sql.getValue().contains("e.started_by = ?"));
        assertTrue(sql.getValue().contains("actor_user.department_id IN (SELECT id FROM actor_department_tree)"));
    }

    @Test void restoreHistoryCalculatesHeartbeatAgeOnlyForRunningRows() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
        PostgresRestoreExecutionService service = new PostgresRestoreExecutionService(
                jdbc, authorization, dataScopes, mock(PostgresRestoreValidationService.class),
                "", "pg_restore", "", "", "", "app", "app-secret", Duration.ofMinutes(10), 1024);
        doReturn(java.util.List.of()).when(jdbc).query(
                anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
        service.list(20);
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

    @Test void acceptsOnlyDedicatedRestoreDatabaseNames() {
        assertDoesNotThrow(() -> PostgresRestoreExecutionService.validateTargetDatabase("duno_restore_ci"));
        assertDoesNotThrow(() -> PostgresRestoreExecutionService.validateTargetDatabase("duno_restore_test_01"));
    }
    @Test void rejectsProductionOrMalformedDatabaseNames() {
        for (String name : new String[] {"duno", "production", "duno_restore_", "duno_restore_prod-main", "duno_restore_x;drop"})
            assertThrows(IllegalArgumentException.class, () -> PostgresRestoreExecutionService.validateTargetDatabase(name));
    }

    @Test void requiresRestoreCredentialsToDifferFromApplicationCredentials() {
        assertDoesNotThrow(() -> PostgresRestoreExecutionService.validateCredentialSeparation(
                "duno_restore", "restore-secret", "duno_app", "application-secret"));
    }

    @Test void rejectsReusingApplicationUsernameOrPassword() {
        assertThrows(IllegalStateException.class, () -> PostgresRestoreExecutionService.validateCredentialSeparation(
                "duno_app", "restore-secret", "duno_app", "application-secret"));
        assertThrows(IllegalStateException.class, () -> PostgresRestoreExecutionService.validateCredentialSeparation(
                "duno_restore", "application-secret", "duno_app", "application-secret"));
    }

    @Test void rejectsMissingRestoreOrApplicationCredentials() {
        assertThrows(IllegalStateException.class, () -> PostgresRestoreExecutionService.validateCredentialSeparation(
                "", "restore-secret", "duno_app", "application-secret"));
        assertThrows(IllegalStateException.class, () -> PostgresRestoreExecutionService.validateCredentialSeparation(
                "duno_restore", "restore-secret", "duno_app", ""));
    }
    @Test void restoreReconciliationGracePeriodRequiresPositiveTimeout() {
        assertEquals(Duration.ofMinutes(125).toMillis(),
                PostgresRestoreExecutionService.staleAfterMillis(Duration.ofMinutes(120)));
        assertThrows(IllegalStateException.class,
                () -> PostgresRestoreExecutionService.staleAfterMillis(Duration.ZERO));
        assertThrows(IllegalStateException.class,
                () -> PostgresRestoreExecutionService.staleAfterMillis(Duration.ofSeconds(-1)));
        assertThrows(IllegalStateException.class,
                () -> PostgresRestoreExecutionService.staleAfterMillis(Duration.ofSeconds(Long.MAX_VALUE)));
    }

    @Test void preservesTimeoutAndLogLimitReasonsWhenPgRestoreIsTerminated() {
        assertEquals("数据库恢复执行超时，事务已终止",
                PostgresRestoreExecutionService.processFailureDetail("数据库恢复执行超时，事务已终止"));
        assertEquals("pg_restore 错误日志超过限制，已终止恢复",
                PostgresRestoreExecutionService.processFailureDetail("pg_restore 错误日志超过限制，已终止恢复"));
    }

    @Test void usesSafeGenericDetailForUnclassifiedPgRestoreExitFailures() {
        assertEquals("pg_restore 恢复失败；目标数据库事务已回滚，请检查工具日志和目标环境",
                PostgresRestoreExecutionService.processFailureDetail(null));
        assertEquals("pg_restore 恢复失败；目标数据库事务已回滚，请检查工具日志和目标环境",
                PostgresRestoreExecutionService.processFailureDetail("  "));
    }

    @Test void mapsOnlyTerminalExecutionStatesToTerminalProgressStages() {
        assertEquals("COMPLETED", PostgresRestoreExecutionService.terminalStage("SUCCEEDED"));
        assertEquals("FAILED", PostgresRestoreExecutionService.terminalStage("FAILED"));
        assertThrows(IllegalArgumentException.class,
                () -> PostgresRestoreExecutionService.terminalStage("RUNNING"));
    }

    @Test void assignsStablePostgresApplicationNamesToRestoreExecutions() {
        assertEquals("duno-restore-1", PostgresRestoreExecutionService.restoreApplicationName(1));
        assertEquals("duno-restore-987654", PostgresRestoreExecutionService.restoreApplicationName(987654));
        assertThrows(IllegalArgumentException.class,
                () -> PostgresRestoreExecutionService.restoreApplicationName(0));
    }

}
