package io.duno.server.identity;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.*;

class PositionQueryServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final PositionQueryService service = new PositionQueryService(jdbc, authorization, dataScopes);

    @Test
    void listPositionsAppliesServerSideRowScopeToRowsAndUserCounts() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        doReturn(java.util.List.of()).when(jdbc).query(
                anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));

        service.listPositions();

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
        assertTrue(sql.getValue().contains("WITH RECURSIVE actor_department_tree"));
        assertTrue(sql.getValue().contains("u.id = ?") || sql.getValue().contains("visible_user.id = ?"));
        assertTrue(sql.getValue().contains("d.id IN (SELECT id FROM actor_department_tree)"));
        assertFalse(sql.getValue().contains("UNION ALL"));
        verify(dataScopes).currentUserScope();
    }

    @Test
    void requiresPositionReadPermissionBeforeQueryingDirectory() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Identity.POSITION_READ);

        assertThrows(IdentityAccessDeniedException.class, service::listPositions);
        verifyNoInteractions(jdbc);
    }
}
