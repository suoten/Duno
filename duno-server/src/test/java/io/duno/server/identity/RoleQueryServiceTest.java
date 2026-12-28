package io.duno.server.identity;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class RoleQueryServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final RoleQueryService service = new RoleQueryService(jdbc, authorization);

    @Test
    void requiresRoleReadPermissionBeforeReadingRoleDetails() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Security.ROLE_READ);

        assertThrows(IdentityAccessDeniedException.class, () -> service.getRole("operator"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsBlankRoleCodeBeforeQueryingDatabase() {
        assertThrows(IllegalArgumentException.class, () -> service.getRole("  "));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Security.ROLE_READ);
        verifyNoInteractions(jdbc);
    }

    @Test
    void requiresRoleReadPermissionBeforeReadingCatalog() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Security.ROLE_READ);

        assertThrows(IdentityAccessDeniedException.class, service::listRoles);
        verifyNoInteractions(jdbc);
    }
}
