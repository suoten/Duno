package io.duno.server.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UserPositionAssignmentServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final UserPositionAssignmentService service = new UserPositionAssignmentService(jdbc, authorization, dataScopes);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void requiresUserManagementPermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Identity.USER_MANAGE);
        assertThrows(IdentityAccessDeniedException.class, () -> service.assign(7L, "engineer"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsInvalidIdentifiers() {
        assertThrows(IllegalArgumentException.class, () -> service.assign(0L, "engineer"));
        assertThrows(IllegalArgumentException.class, () -> service.assign(7L, " "));
        verifyNoInteractions(jdbc);
    }

    @Test
    void assignsDepartmentPositionAndAudits() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("security-operator")))
                .thenReturn(2L);
        when(jdbc.queryForObject(contains("SELECT id, department_id, status"), any(RowMapper.class), eq(7L)))
                .thenReturn(new UserPositionAssignmentService.UserTarget(7L, 10L, "ACTIVE"));
        when(jdbc.queryForObject(contains("SELECT id, department_id, status"), any(RowMapper.class), eq("engineer")))
                .thenReturn(new UserPositionAssignmentService.PositionTarget(4L, 10L, "ACTIVE"));
        when(jdbc.update(contains("INSERT INTO duno_user_position"), eq(7L), eq(4L), eq(2L))).thenReturn(1);
        when(jdbc.update(contains("INSERT INTO duno_security_event"), eq("USER_POSITION_ASSIGNED"),
                eq(2L), eq(7L), eq("engineer"))).thenReturn(1);

        assertTrue(service.assign(7L, "engineer"));
        verify(dataScopes).requireUserWithinCurrentScope(7L);
        verify(jdbc).update(contains("INSERT INTO duno_security_event"), eq("USER_POSITION_ASSIGNED"),
                eq(2L), eq(7L), eq("engineer"));
    }

    @Test
    void rejectsCrossDepartmentPosition() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("security-operator")))
                .thenReturn(2L);
        when(jdbc.queryForObject(contains("SELECT id, department_id, status"), any(RowMapper.class), eq(7L)))
                .thenReturn(new UserPositionAssignmentService.UserTarget(7L, 10L, "ACTIVE"));
        when(jdbc.queryForObject(contains("SELECT id, department_id, status"), any(RowMapper.class), eq("engineer")))
                .thenReturn(new UserPositionAssignmentService.PositionTarget(4L, 11L, "ACTIVE"));

        assertThrows(IdentityAccessDeniedException.class, () -> service.assign(7L, "engineer"));
        verify(jdbc, never()).update(contains("INSERT INTO duno_user_position"), any(), any(), any());
    }

    @Test
    void rejectsDisabledPosition() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("security-operator")))
                .thenReturn(2L);
        when(jdbc.queryForObject(contains("SELECT id, department_id, status"), any(RowMapper.class), eq(7L)))
                .thenReturn(new UserPositionAssignmentService.UserTarget(7L, 10L, "ACTIVE"));
        when(jdbc.queryForObject(contains("SELECT id, department_id, status"), any(RowMapper.class), eq("engineer")))
                .thenReturn(new UserPositionAssignmentService.PositionTarget(4L, 10L, "DISABLED"));

        assertThrows(IdentityAccessDeniedException.class, () -> service.assign(7L, "engineer"));
    }

    private static void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("security-operator", "n/a", List.of()));
    }
}
