package io.duno.server.identity;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;\nimport static org.junit.jupiter.api.Assertions.assertTrue;\nimport static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.*;

class UserQueryServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final UserQueryService service = new UserQueryService(jdbc, authorization, dataScopes);

    @Test
    void userDirectoryRecursiveScopeQueryDeduplicatesDepartmentCycles() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(0L);
        doReturn(java.util.List.of()).when(jdbc).query(
                anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));

        service.searchUsers(null, null, null, 0, 20);

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(sql.capture(), eq(Long.class), any(Object[].class));
        assertTrue(sql.getValue().contains("WITH RECURSIVE actor_department_tree"));
        assertTrue(sql.getValue().matches("(?s).*\\n\\s*UNION\\s*\\n.*"));
        assertFalse(sql.getValue().contains("UNION ALL"));
    }

    @Test
    void requiresUserReadPermissionBeforeQueryingDirectory() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Identity.USER_READ);

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.searchUsers(null, null, null, 0, 20));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsInvalidPageAndSizeBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.searchUsers(null, null, null, -1, 20));
        assertThrows(IllegalArgumentException.class,
                () -> service.searchUsers(null, null, null, 0, 0));
        assertThrows(IllegalArgumentException.class,
                () -> service.searchUsers(null, null, null, 0, 101));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsInvalidDepartmentAndOversizedFiltersBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.searchUsers(null, null, 0L, 0, 20));
        assertThrows(IllegalArgumentException.class,
                () -> service.searchUsers("x".repeat(101), null, null, 0, 20));
        assertThrows(IllegalArgumentException.class,
                () -> service.searchUsers(null, "x".repeat(21), null, 0, 20));
        verifyNoInteractions(jdbc);
    }
}
