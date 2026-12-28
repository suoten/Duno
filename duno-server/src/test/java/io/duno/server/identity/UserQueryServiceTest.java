package io.duno.server.identity;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class UserQueryServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserQueryService service = new UserQueryService(jdbc, authorization);

    @Test
    void requiresUserReadPermissionBeforeQueryingDirectory() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Identity.USER_READ);

        assertThrows(IdentityAccessDeniedException.class, service::listUsers);
        verifyNoInteractions(jdbc);
    }
}
