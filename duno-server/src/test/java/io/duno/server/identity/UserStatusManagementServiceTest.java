package io.duno.server.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UserStatusManagementServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final UserStatusManagementService service = new UserStatusManagementService(jdbc, authorization, dataScopes);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void requiresManagePermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Identity.USER_MANAGE);

        assertThrows(IdentityAccessDeniedException.class, () -> service.changeStatus(9L, "DISABLED"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsInvalidStatusAndIdBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.changeStatus(0L, "DISABLED"));
        assertThrows(IllegalArgumentException.class, () -> service.changeStatus(9L, "LOCKED"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void doesNotAllowUnlockingThroughUserManagement() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("operator", "n/a"));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator")))
                .thenReturn(1L);
        when(jdbc.queryForObject(contains("SELECT status FROM duno_user"), eq(String.class), eq(9L)))
                .thenReturn("LOCKED");

        assertThrows(IdentityAccessDeniedException.class, () -> service.changeStatus(9L, "ACTIVE"));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void preventsOperatorFromDisablingTheirOwnAccount() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("operator", "n/a"));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator")))
                .thenReturn(1L);
        when(jdbc.queryForObject(contains("SELECT status FROM duno_user"), eq(String.class), eq(1L)))
                .thenReturn("ACTIVE");

        assertThrows(IdentityAccessDeniedException.class, () -> service.changeStatus(1L, "DISABLED"));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }
}
