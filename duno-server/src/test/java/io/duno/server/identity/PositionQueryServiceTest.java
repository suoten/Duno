package io.duno.server.identity;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class PositionQueryServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final PositionQueryService service = new PositionQueryService(jdbc, authorization, dataScopes);

    @Test
    void requiresPositionReadPermissionBeforeQueryingDirectory() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Identity.POSITION_READ);

        assertThrows(IdentityAccessDeniedException.class, service::listPositions);
        verifyNoInteractions(jdbc);
    }
}
