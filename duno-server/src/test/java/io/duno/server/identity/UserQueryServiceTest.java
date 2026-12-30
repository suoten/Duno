package io.duno.server.identity;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class UserQueryServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final UserQueryService service = new UserQueryService(jdbc, authorization, dataScopes);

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
