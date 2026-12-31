package io.duno.server.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PositionManagementServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final PositionManagementService service = new PositionManagementService(jdbc, authorization, dataScopes);

    @AfterEach
    void clearContext() { SecurityContextHolder.clearContext(); }

    private void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("admin", "n/a", java.util.List.of()));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("admin")))
                .thenReturn(7L);
    }

    @Test
    void requiresManagePermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Identity.POSITION_MANAGE);
        assertThrows(IdentityAccessDeniedException.class, () -> service.disable(1));
        verifyNoInteractions(jdbc);
    }

    @Test
    void validatesTextBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.create("OPS", " ", 1, 0));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsPositionCreationOutsideCurrentDepartmentScope() {
        doThrow(new IdentityAccessDeniedException("out of scope"))
                .when(dataScopes).requireDepartmentWithinCurrentScope(99L);

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.create("OPS", "Operations", 99L, 0));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsUpdatingPositionOutsideCurrentScopeBeforeWrite() {
        when(jdbc.queryForObject(contains("SELECT status FROM duno_position"),
                eq(String.class), eq(4L))).thenReturn("ACTIVE");
        doThrow(new IdentityAccessDeniedException("out of scope"))
                .when(dataScopes).requirePositionWithinCurrentScope(4L);

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.update(4L, "Renamed", 0));
        verify(jdbc, never()).update(startsWith("UPDATE duno_position"), any(), any(), any());
    }

    @Test
    void preventsDisablingAssignedPosition() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT status FROM duno_position"), eq(String.class), eq(4L)))
                .thenReturn("ACTIVE");
        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM duno_user_position"), eq(Integer.class), eq(4L)))
                .thenReturn(2);
        assertThrows(IdentityAccessDeniedException.class, () -> service.disable(4));
        verify(jdbc, never()).update(startsWith("UPDATE duno_position"), any(), any());
    }
}
