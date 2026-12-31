package io.duno.server.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DepartmentManagementServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final DepartmentManagementService service = new DepartmentManagementService(jdbc, authorization, dataScopes);

    @AfterEach
    void clearSecurityContext() { SecurityContextHolder.clearContext(); }

    private void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("admin", "n/a", java.util.List.of()));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("admin")))
                .thenReturn(7L);
    }

    @Test
    void rejectsInvalidDepartmentNameBeforeDatabaseWrite() {
        assertThrows(IllegalArgumentException.class, () -> service.create("OPS", " ", null, 0));
        verifyNoInteractions(jdbc);
    }

    @Test
    void requiresManagePermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Identity.DEPARTMENT_MANAGE);
        assertThrows(IdentityAccessDeniedException.class, () -> service.disable(1));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsRootDepartmentCreationWithoutAllDataScope() {
        doThrow(new IdentityAccessDeniedException("out of scope"))
                .when(dataScopes).requireRootDepartmentManagement();

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.create("ROOT", "Root", null, 0));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsUpdatingDepartmentOutsideCurrentScopeBeforeWrite() {
        when(jdbc.queryForObject(contains("SELECT status FROM duno_department"),
                eq(String.class), eq(3L))).thenReturn("ACTIVE");
        doThrow(new IdentityAccessDeniedException("out of scope"))
                .when(dataScopes).requireDepartmentWithinCurrentScope(3L);

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.update(3L, "Renamed", 3L, 0));
        verify(jdbc, never()).update(startsWith("UPDATE duno_department"), any(), any(), any(), any());
    }

    @Test
    void preventsDisablingDepartmentWithUsers() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT status FROM duno_department"), eq(String.class), eq(3L)))
                .thenReturn("ACTIVE");
        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM duno_user"), eq(Integer.class), eq(3L)))
                .thenReturn(1);
        assertThrows(IdentityAccessDeniedException.class, () -> service.disable(3));
        verify(jdbc, never()).update(startsWith("UPDATE duno_department"), any(), any());
    }
}
