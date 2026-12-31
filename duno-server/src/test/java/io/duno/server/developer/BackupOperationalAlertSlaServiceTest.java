package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackupOperationalAlertSlaServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final BackupOperationalAlertSlaService service = service(Duration.ofMinutes(30),
            Duration.ofMinutes(15), Duration.ofMinutes(5), Duration.ofHours(8),
            Duration.ofHours(4), Duration.ofHours(1));

    @Test
    void escalatesOverdueAlertsWithDatabaseLocksAndIdempotentStageEvidence() {
        when(jdbc.update(contains("FOR UPDATE OF a SKIP LOCKED"), any(Object[].class))).thenReturn(3);

        int escalated = service.escalateOverdueAlerts();

        assertEquals(3, escalated);
        verify(jdbc).update(contains("ON CONFLICT (alert_id, stage) DO NOTHING"), any(Object[].class));
        verify(jdbc).update(argThat(sql -> sql.contains("severity = CASE")
                && sql.contains("sla_escalation_count = a.sla_escalation_count + 1")), any(Object[].class));
    }

    @Test
    void escalationUsesSeveritySpecificAcknowledgementAndResolutionThresholds() {
        service.escalateOverdueAlerts();

        var captor = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(anyString(), captor.capture());
        Object[] args = captor.getValue();
        assertEquals(18, args.length);
        assertEquals(300_000L, args[0]);
        assertEquals(900_000L, args[1]);
        assertEquals(1_800_000L, args[2]);
        assertEquals(3_600_000L, args[3]);
        assertEquals(14_400_000L, args[4]);
        assertEquals(28_800_000L, args[5]);
    }

    @Test
    void escalationHistoryRequiresReadPermissionAndBoundsLimit() {
        assertThrows(IllegalArgumentException.class, () -> service.history(1, 201));
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service.history(1, 20));
        verifyNoInteractions(jdbc);
    }

    @Test
    void slaPerformanceRequiresAllDataScope() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        assertThrows(IdentityAccessDeniedException.class, () -> service.performance(20));
        verifyNoInteractions(jdbc);
    }

    @Test
    void returnsPersistedEscalationEvidence() {
        var expected = new BackupOperationalAlertSlaService.Escalation(7, 1, "ACKNOWLEDGEMENT",
                "WARNING", "CRITICAL", 900_000, Instant.now(), Instant.now());
        when(jdbc.query(contains("FROM duno_backup_operational_alert_escalation"),
                any(RowMapper.class), eq(1L), eq(20))).thenReturn(List.of(expected));

        var history = service.history(1, 20);

        assertEquals(List.of(expected), history);
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
    }

    @Test
    void returnsOwnerScopedSlaPerformanceAndThirtyDayWorkload() {
        var expected = List.of(new BackupOperationalAlertSlaService.AssigneePerformance(
                42L, "operator42", "Operator Forty Two", 2, 1, 8, 6, 4,
                5, 1, 83.3, 3, 1, 75.0, 120_000.0, 900_000.0));
        when(jdbc.query(contains("WITH action_stats AS"), any(RowMapper.class), eq(50)))
                .thenReturn(expected);

        var report = service.performance(50);

        assertEquals(expected, report);
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        verify(jdbc).query(argThat(sql -> sql.contains("INTERVAL '30 days'")
                && sql.contains("assignee_user_id")
                && sql.contains("acknowledgement_sla_compliance_percent")
                && sql.contains("resolution_sla_compliance_percent")
                && sql.contains("average_resolution_ms")), any(RowMapper.class), eq(50));
    }

    @Test
    void performanceRejectsInvalidLimitAndMissingReadPermission() {
        assertThrows(IllegalArgumentException.class, () -> service.performance(101));
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service.performance(20));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsInvalidSlaConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> service(Duration.ZERO, Duration.ofMinutes(1),
                Duration.ofMinutes(1), Duration.ofHours(1), Duration.ofHours(1), Duration.ofHours(1)));
        assertThrows(IllegalArgumentException.class, () -> service(Duration.ofDays(31), Duration.ofMinutes(1),
                Duration.ofMinutes(1), Duration.ofHours(1), Duration.ofHours(1), Duration.ofHours(1)));
    }

    private BackupOperationalAlertSlaService service(Duration infoAck, Duration warningAck,
            Duration criticalAck, Duration infoResolution, Duration warningResolution,
            Duration criticalResolution) {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, true, false, false));
        return new BackupOperationalAlertSlaService(jdbc, authorization, dataScopes, infoAck, warningAck,
                criticalAck, infoResolution, warningResolution, criticalResolution);
    }
}
