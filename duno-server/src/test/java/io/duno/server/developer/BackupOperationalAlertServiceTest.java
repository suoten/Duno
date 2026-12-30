package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.junit.jupiter.api.AfterEach;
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
    private final BackupOperationalAlertService service = new BackupOperationalAlertService(jdbc, authorization);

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
                eq(1L), eq(42L), eq("ACKNOWLEDGED"), eq("正在排查"));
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
                eq(1L), eq(42L), eq("RESOLVED"), eq("已完成修复并验证"));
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

    private void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("operator", "n/a", List.of()));
    }

    private BackupOperationalAlertService.Alert alert(long id, String status, long occurrences) {
        Instant now = Instant.now();
        boolean acknowledged = "ACKNOWLEDGED".equals(status) || "RESOLVED".equals(status);
        boolean resolved = "RESOLVED".equals(status);
        return new BackupOperationalAlertService.Alert(id, "BACKUP_STORAGE_LOW_SPACE", "WARNING",
                status, "low", now, now, acknowledged ? now : null, acknowledged ? 42L : null,
                acknowledged ? "已确认" : null, resolved ? now : null, resolved ? 42L : null,
                resolved ? "已处理" : null, occurrences);
    }
}
