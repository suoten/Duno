package io.duno.server.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UserDepartmentAssignmentServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final UserDepartmentAssignmentService service = new UserDepartmentAssignmentService(jdbc, authorization, dataScopes);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void requiresUserManagePermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Identity.USER_MANAGE);
        assertThrows(IdentityAccessDeniedException.class, () -> service.assign(8L, 3L));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsInvalidIdentifiersBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.assign(0L, 3L));
        assertThrows(IllegalArgumentException.class, () -> service.assign(8L, 0L));
        verifyNoInteractions(jdbc);
    }

    @Test
    void transfersUserAndWritesAuditInSameTransaction() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("operator", "n/a", java.util.List.of()));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator")))
                .thenReturn(1L);
        when(jdbc.queryForObject(contains("SELECT department_id FROM duno_user"), eq(Long.class), eq(8L)))
                .thenReturn(2L);
        when(jdbc.queryForObject(contains("SELECT status FROM duno_department"), eq(String.class), eq(3L)))
                .thenReturn("ACTIVE");
        when(jdbc.update(contains("UPDATE duno_user"), eq(3L), eq(8L))).thenReturn(1);
        when(jdbc.update(contains("INSERT INTO duno_security_event"), eq(1L), eq(8L), eq(2L), eq(3L)))
                .thenReturn(1);

        assertTrue(service.assign(8L, 3L));
        verify(jdbc).update(contains("UPDATE duno_user"), eq(3L), eq(8L));
        verify(jdbc).update(contains("INSERT INTO duno_security_event"), eq(1L), eq(8L), eq(2L), eq(3L));
    }

    @Test
    void sameDepartmentIsIdempotent() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("operator", "n/a", java.util.List.of()));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator")))
                .thenReturn(1L);
        when(jdbc.queryForObject(contains("SELECT department_id FROM duno_user"), eq(Long.class), eq(8L)))
                .thenReturn(3L);

        assertFalse(service.assign(8L, 3L));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }
}
