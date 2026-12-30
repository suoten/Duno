package io.duno.server.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import java.util.List;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UserRoleAssignmentServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final UserRoleAssignmentService service = new UserRoleAssignmentService(jdbc, authorization, dataScopes);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void requiresRoleManagementPermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Security.ROLE_MANAGE);
        assertThrows(IdentityAccessDeniedException.class, () -> service.assign(7L, "operator"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsInvalidUserAndRoleCodes() {
        assertThrows(IllegalArgumentException.class, () -> service.assign(0L, "operator"));
        assertThrows(IllegalArgumentException.class, () -> service.assign(7L, " "));
        verifyNoInteractions(jdbc);
    }

    @Test
    void refusesPrivilegedSodRole() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("security-operator")))
                .thenReturn(2L);
        when(jdbc.queryForObject(contains("SELECT status FROM duno_user"), eq(String.class), eq(7L)))
                .thenReturn("ACTIVE");
        when(jdbc.queryForObject(contains("privileged_sod = FALSE"), eq(Long.class), eq("sys_admin")))
                .thenThrow(new org.springframework.dao.EmptyResultDataAccessException(1));

        assertThrows(IdentityAccessDeniedException.class, () -> service.assign(7L, "sys_admin"));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void assignsOrdinaryRoleAndWritesAuditEvent() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("security-operator")))
                .thenReturn(2L);
        when(jdbc.queryForObject(contains("SELECT status FROM duno_user"), eq(String.class), eq(7L)))
                .thenReturn("ACTIVE");
        when(jdbc.queryForObject(contains("privileged_sod = FALSE"), eq(Long.class), eq("operator")))
                .thenReturn(4L);
        when(jdbc.update(contains("INSERT INTO duno_user_role"), eq(7L), eq(4L), eq(2L))).thenReturn(1);
        when(jdbc.update(contains("INSERT INTO duno_security_event"), eq("USER_ROLE_ASSIGNED"),
                eq(2L), eq(7L), eq("operator"))).thenReturn(1);

        verify(dataScopes).requireUserWithinCurrentScope(7L);
        assertTrue(service.assign(7L, "operator"));
        verify(jdbc).update(contains("INSERT INTO duno_security_event"), eq("USER_ROLE_ASSIGNED"),
                eq(2L), eq(7L), eq("operator"));
    }

    @Test
    void duplicateAssignmentIsIdempotentAndDoesNotAudit() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("security-operator")))
                .thenReturn(2L);
        when(jdbc.queryForObject(contains("SELECT status FROM duno_user"), eq(String.class), eq(7L)))
                .thenReturn("ACTIVE");
        when(jdbc.queryForObject(contains("privileged_sod = FALSE"), eq(Long.class), eq("operator")))
                .thenReturn(4L);
        when(jdbc.update(contains("INSERT INTO duno_user_role"), eq(7L), eq(4L), eq(2L))).thenReturn(0);

        assertFalse(service.assign(7L, "operator"));
        verify(jdbc, never()).update(contains("INSERT INTO duno_security_event"), any(), any(), any(), any());
    }

    @Test
    void disabledOrdinaryRoleCannotBeAssigned() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("security-operator")))
                .thenReturn(2L);
        when(jdbc.queryForObject(contains("SELECT status FROM duno_user"), eq(String.class), eq(7L)))
                .thenReturn("ACTIVE");
        when(jdbc.queryForObject(contains("privileged_sod = FALSE"), eq(Long.class), eq("archived")))
                .thenThrow(new org.springframework.dao.EmptyResultDataAccessException(1));

        assertThrows(IdentityAccessDeniedException.class, () -> service.assign(7L, "archived"));
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(sql.capture(), eq(Long.class), eq("archived"));
        assertTrue(sql.getValue().contains("status = 'ACTIVE'"));
        verify(jdbc, never()).update(contains("INSERT INTO duno_user_role"), any(), any(), any());
    }

    @Test
    void disabledOrdinaryRoleCanStillBeRevoked() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("security-operator")))
                .thenReturn(2L);
        when(jdbc.queryForObject(contains("SELECT status FROM duno_user"), eq(String.class), eq(7L)))
                .thenReturn("ACTIVE");
        when(jdbc.queryForObject(contains("privileged_sod = FALSE"), eq(Long.class), eq("operator")))
                .thenReturn(4L);
        when(jdbc.update(contains("DELETE FROM duno_user_role"), eq(7L), eq(4L))).thenReturn(1);
        when(jdbc.update(contains("INSERT INTO duno_security_event"), eq("USER_ROLE_REVOKED"),
                eq(2L), eq(7L), eq("operator"))).thenReturn(1);

        assertTrue(service.revoke(7L, "operator"));
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(sql.capture(), eq(Long.class), eq("operator"));
        assertFalse(sql.getValue().contains("status = 'ACTIVE'"));
    }

    private static void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("security-operator", "n/a", List.of()));
    }
}
