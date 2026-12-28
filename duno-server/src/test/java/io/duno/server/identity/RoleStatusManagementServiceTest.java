package io.duno.server.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RoleStatusManagementServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final RoleStatusManagementService service = new RoleStatusManagementService(jdbc, authorization);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("security-operator", "n/a", List.of()));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("security-operator")))
                .thenReturn(7L);
        when(jdbc.queryForMap(contains("FROM duno_role"), eq("operator")))
                .thenReturn(Map.of("id", 20L, "status", "ACTIVE", "privileged_sod", false));
    }

    @Test
    void disablesOrdinaryRoleAndRecordsAuditEvent() {
        authenticate();
        when(jdbc.update(contains("UPDATE duno_role"), eq("DISABLED"), eq(20L))).thenReturn(1);
        when(jdbc.update(contains("INSERT INTO duno_security_event"), eq("ROLE_DISABLED"),
                eq(7L), eq("operator"), eq("ACTIVE"), eq("DISABLED"))).thenReturn(1);

        assertTrue(service.changeStatus("operator", "DISABLED"));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Security.ROLE_MANAGE);
        verify(jdbc).update(contains("INSERT INTO duno_security_event"), eq("ROLE_DISABLED"),
                eq(7L), eq("operator"), eq("ACTIVE"), eq("DISABLED"));
    }

    @Test
    void noopsWhenStatusIsUnchanged() {
        authenticate();
        assertFalse(service.changeStatus("operator", "ACTIVE"));
        verify(jdbc, never()).update(contains("UPDATE duno_role"), any(), any());
        verify(jdbc, never()).update(contains("INSERT INTO duno_security_event"), any(), any(), any(), any(), any());
    }

    @Test
    void rejectsUnknownStatusesBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.changeStatus("operator", "SUSPENDED"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void requiresRoleManagementPermission() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Security.ROLE_MANAGE);
        assertThrows(IdentityAccessDeniedException.class, () -> service.changeStatus("operator", "DISABLED"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void refusesToDisablePrivilegedRoles() {
        authenticate();
        when(jdbc.queryForMap(contains("FROM duno_role"), eq("sys_admin")))
                .thenReturn(Map.of("id", 1L, "status", "ACTIVE", "privileged_sod", true));
        assertThrows(IdentityAccessDeniedException.class, () -> service.changeStatus("sys_admin", "DISABLED"));
        verify(jdbc, never()).update(contains("UPDATE duno_role"), any(), any());
    }
}
