package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackupOperationalAlertServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final BackupOperationalAlertService service = new BackupOperationalAlertService(jdbc, authorization, dataScopes);

    @BeforeEach
    void grantAllScopeForExistingOperationalTests() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, true, false, false));
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void upsertsOneActiveEventAndRefreshesOccurrenceCounter() {
        when(jdbc.queryForObject(contains("ON CONFLICT (event_type)"), any(RowMapper.class),
                eq("BACKUP_STORAGE_LOW_SPACE"), eq("WARNING"), anyString()))
                .thenReturn(alert(1, "OPEN", 3));

        var saved = service.observe("BACKUP_STORAGE_LOW_SPACE", "WARNING", "low");

        assertEquals("OPEN", saved.status());
        assertEquals(3, saved.occurrenceCount());
        verify(jdbc).queryForObject(contains("status IN ('OPEN', 'ACKNOWLEDGED')"),
                any(RowMapper.class), eq("BACKUP_STORAGE_LOW_SPACE"), eq("WARNING"), eq("low"));
    }

    @Test
    void automaticRecoveryResolvesOpenAndAcknowledgedAlerts() {
        service.resolve("BACKUP_STORAGE_LOW_SPACE");
        verify(jdbc).update(contains("status IN ('OPEN', 'ACKNOWLEDGED')"),
                eq("BACKUP_STORAGE_LOW_SPACE"));
    }

    @Test
    void validatesEventInputBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.observe("bad type", "WARNING", "x"));
        assertThrows(IllegalArgumentException.class, () -> service.observe("VALID_TYPE", "UNKNOWN", "x"));
        assertThrows(IllegalArgumentException.class, () -> service.observe("VALID_TYPE", "INFO", ""));
        verifyNoInteractions(jdbc);
    }

    @Test
    void historyRequiresPermissionAndBoundsLimit() {
        assertThrows(IllegalArgumentException.class, () -> service.history(201));
        verifyNoInteractions(jdbc);
    }

    @Test
    void metricsRequireReadPermissionAndExposeRollingThirtyDayMeasures() {
        when(jdbc.queryForObject(contains("average_acknowledgement_ms"), any(RowMapper.class)))
                .thenReturn(new BackupOperationalAlertService.AlertMetrics(3, 2, 1, 12, 4500.0, 18000.0));

        var metrics = service.metrics();

        assertEquals(3, metrics.openCount());
        assertEquals(2, metrics.acknowledgedCount());
        assertEquals(1, metrics.criticalCount());
        assertEquals(12, metrics.eventsLast30Days());
        assertEquals(4500.0, metrics.averageAcknowledgementMs());
        assertEquals(18000.0, metrics.averageResolutionMs());
        verify(jdbc).queryForObject(contains("INTERVAL '30 days'"), any(RowMapper.class));
    }

    @Test
    void globalAlertHistoryRequiresAllDataScope() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        assertThrows(IdentityAccessDeniedException.class, () -> service.history(20));
        verifyNoInteractions(jdbc);
    }

    @Test
    void metricsRequireReadPermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);

        assertThrows(IdentityAccessDeniedException.class, service::metrics);
        verifyNoInteractions(jdbc);
    }

    @Test
    void acknowledgeRecordsAuthenticatedActorAndReason() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator")))
                .thenReturn(42L);
        when(jdbc.queryForObject(contains("FOR UPDATE"), any(RowMapper.class), eq(1L)))
                .thenReturn(alert(1, "OPEN", 2));
        when(jdbc.queryForObject(contains("UPDATE duno_backup_operational_alert"), any(RowMapper.class),
                eq(42L), eq("正在排查"), eq(1L))).thenReturn(alert(1, "ACKNOWLEDGED", 2));

        var saved = service.acknowledge(1, " 正在排查 ");

        assertEquals("ACKNOWLEDGED", saved.status());
        verify(jdbc).update(contains("INSERT INTO duno_backup_operational_alert_action"),
                eq(1L), eq(42L), eq("ACKNOWLEDGED"), eq("正在排查"), isNull(), isNull());
    }

    @Test
    void manualResolutionRecordsAuthenticatedActorAndReason() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator")))
                .thenReturn(42L);
        when(jdbc.queryForObject(contains("FOR UPDATE"), any(RowMapper.class), eq(1L)))
                .thenReturn(alert(1, "ACKNOWLEDGED", 2));
        when(jdbc.queryForObject(contains("UPDATE duno_backup_operational_alert"), any(RowMapper.class),
                eq(42L), eq("已完成修复并验证"), eq(1L))).thenReturn(alert(1, "RESOLVED", 2));

        var saved = service.resolveManually(1, "已完成修复并验证");

        assertEquals("RESOLVED", saved.status());
        verify(jdbc).update(contains("INSERT INTO duno_backup_operational_alert_action"),
                eq(1L), eq(42L), eq("RESOLVED"), eq("已完成修复并验证"), isNull(), isNull());
    }

    @Test
    void assignsAndReassignsActiveAlertWithAuditedTarget() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator")))
                .thenReturn(42L);
        when(jdbc.queryForObject(contains("FOR UPDATE"), any(RowMapper.class), eq(1L)))
                .thenReturn(alert(1, "OPEN", 2), alertAssigned(1, "ACKNOWLEDGED", 84L));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user WHERE id = ?"), eq(Long.class), eq(84L)))
                .thenReturn(84L);
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user WHERE id = ?"), eq(Long.class), eq(85L)))
                .thenReturn(85L);
        when(jdbc.queryForObject(contains("SET assignee_user_id"), any(RowMapper.class),
                eq(84L), eq("首轮分派"), eq(1L))).thenReturn(alertAssigned(1, "OPEN", 84L));
        when(jdbc.queryForObject(contains("SET assignee_user_id"), any(RowMapper.class),
                eq(85L), eq("转交二线"), eq(1L))).thenReturn(alertAssigned(1, "ACKNOWLEDGED", 85L));

        var assigned = service.assign(1, 84, "首轮分派");
        var reassigned = service.assign(1, 85, "转交二线");

        assertEquals(84L, assigned.assigneeUserId());
        assertEquals(85L, reassigned.assigneeUserId());
        verify(jdbc).update(contains("target_user_id"), eq(1L), eq(42L), eq("ASSIGNED"),
                eq("首轮分派"), eq(84L), eq(84L));
        verify(jdbc).update(contains("target_user_id"), eq(1L), eq(42L), eq("REASSIGNED"),
                eq("转交二线"), eq(85L), eq(85L));
        verify(jdbc).update(contains("INSERT INTO duno_user_notification"),
                eq(84L), eq("BACKUP_ALERT_ASSIGNED"), eq("收到备份运维告警"),
                contains("首轮分派"), eq(1L),
                eq("backup-alert-assignment-1-" + assigned.assignedAt().toEpochMilli()));
        verify(jdbc).update(contains("INSERT INTO duno_user_notification"),
                eq(85L), eq("BACKUP_ALERT_REASSIGNED"), eq("收到备份运维告警"),
                contains("转交二线"), eq(1L),
                eq("backup-alert-assignment-1-" + reassigned.assignedAt().toEpochMilli()));
    }

    @Test
    void assignmentRejectsInactiveOrMissingTargetAndResolvedAlerts() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator")))
                .thenReturn(42L);
        when(jdbc.queryForObject(contains("FOR UPDATE"), any(RowMapper.class), eq(1L)))
                .thenReturn(alert(1, "OPEN", 2), alert(1, "RESOLVED", 2));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user WHERE id = ?"), eq(Long.class), eq(99L)))
                .thenThrow(new org.springframework.dao.EmptyResultDataAccessException(1));
        assertThrows(IllegalArgumentException.class, () -> service.assign(1, 99, "分派"));
        assertThrows(IllegalStateException.class, () -> service.assign(1, 84, "分派"));
        verify(jdbc, never()).update(contains("INSERT INTO duno_backup_operational_alert_action"),
                any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void assignmentRequiresManagePermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        assertThrows(IdentityAccessDeniedException.class, () -> service.assign(1, 84, "分派"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void cannotAcknowledgeAlreadyResolvedAlert() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator")))
                .thenReturn(42L);
        when(jdbc.queryForObject(contains("FOR UPDATE"), any(RowMapper.class), eq(1L)))
                .thenReturn(alert(1, "RESOLVED", 2));

        assertThrows(IllegalStateException.class, () -> service.acknowledge(1, "已查看"));
        verify(jdbc, never()).update(contains("INSERT INTO duno_backup_operational_alert_action"),
                any(), any(), any(), any());
    }

    @Test
    void manualActionsRequireManagePermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);

        assertThrows(IdentityAccessDeniedException.class, () -> service.acknowledge(1, "已接手"));
        assertThrows(IdentityAccessDeniedException.class, () -> service.resolveManually(1, "已修复"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsBlankActionNoteBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.acknowledge(1, "  "));
        verifyNoInteractions(jdbc);
    }

    @Test
    void searchesOnlyActiveAssigneeCandidatesWithBoundedKeyword() {
        var expected = List.of(new BackupOperationalAlertService.AlertAssigneeCandidate(
                84L, "operator84", "Operator Eighty Four"));
        when(jdbc.query(contains("FROM duno_user"), any(RowMapper.class),
                eq("operator"), eq("operator"), eq("operator"), eq(20))).thenReturn(expected);

        var candidates = service.searchAssignees(" operator ", 20);

        assertEquals(expected, candidates);
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        verify(jdbc).query(contains("status = 'ACTIVE'"), any(RowMapper.class),
                eq("operator"), eq("operator"), eq("operator"), eq(20));
    }

    @Test
    void assigneeSearchRejectsInvalidBoundsBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.searchAssignees("x", 51));
        assertThrows(IllegalArgumentException.class, () -> service.searchAssignees("x".repeat(101), 20));
        assertThrows(IdentityAccessDeniedException.class, () -> {
            doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                    .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
            service.searchAssignees("x", 20);
        });
        verifyNoInteractions(jdbc);
    }

    @Test
    void assignedToCurrentUserReturnsOnlyAlertsOwnedByAuthenticatedAccount() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator")))
                .thenReturn(42L);
        var expected = List.of(alertAssigned(7, "OPEN", 42L));
        when(jdbc.query(contains("WHERE assignee_user_id = ?"), any(RowMapper.class), eq(42L), eq(50)))
                .thenReturn(expected);

        var alerts = service.assignedToCurrentUser(50);

        assertEquals(expected, alerts);
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        verify(jdbc).query(contains("ORDER BY CASE WHEN status = 'RESOLVED'"), any(RowMapper.class),
                eq(42L), eq(50));
    }

    @Test
    void assignedAlertsRequireAuthenticatedUserAndBoundedLimit() {
        assertThrows(IllegalArgumentException.class, () -> service.assignedToCurrentUser(201));
        assertThrows(IdentityAccessDeniedException.class, () -> service.assignedToCurrentUser(20));
        verifyNoInteractions(jdbc);
    }

    private void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("operator", "n/a", List.of()));
    }

    private BackupOperationalAlertService.Alert alertAssigned(long id, String status, long assignee) {
        var base = alert(id, status, 2);
        return new BackupOperationalAlertService.Alert(base.id(), base.eventType(), base.severity(),
                base.status(), base.summary(), base.firstSeenAt(), base.lastSeenAt(), base.acknowledgedAt(),
                base.acknowledgedBy(), base.acknowledgementNote(), base.resolvedAt(), base.resolvedBy(),
                base.resolutionReason(), base.occurrenceCount(), assignee, Instant.now(), "分派说明", 0, null);
    }

    private BackupOperationalAlertService.Alert alert(long id, String status, long occurrences) {
        Instant now = Instant.now();
        boolean acknowledged = "ACKNOWLEDGED".equals(status) || "RESOLVED".equals(status);
        boolean resolved = "RESOLVED".equals(status);
        return new BackupOperationalAlertService.Alert(id, "BACKUP_STORAGE_LOW_SPACE", "WARNING",
                status, "low", now, now, acknowledged ? now : null, acknowledged ? 42L : null,
                acknowledged ? "已确认" : null, resolved ? now : null, resolved ? 42L : null,
                resolved ? "已处理" : null, occurrences, null, null, null, 0, null);
    }
}
