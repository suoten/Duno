package io.duno.server.identity;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class DepartmentQueryServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final DepartmentQueryService service = new DepartmentQueryService(jdbc, authorization, dataScopes);

    @Test
    void requiresDepartmentReadPermissionBeforeQueryingDirectory() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Identity.DEPARTMENT_READ);

        assertThrows(IdentityAccessDeniedException.class, service::listDepartments);
        verifyNoInteractions(jdbc);
    }
}
