package io.duno.server.navigation;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NavigationServiceTest {
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final NavigationService service = new NavigationService(authorization);

    @Test
    void returnsOnlySectionsVisibleThroughCurrentDatabaseGrants() {
        when(authorization.hasCurrentUserPermission(PermissionCodes.Identity.USER_READ)).thenReturn(true);
        when(authorization.hasCurrentUserPermission(PermissionCodes.Developer.MODEL_READ)).thenReturn(true);
        when(authorization.hasCurrentUserPermission(PermissionCodes.Audit.EVENT_READ)).thenReturn(true);

        NavigationService.NavigationResponse response = service.currentNavigation();

        assertEquals(java.util.List.of("overview", "identity", "security", "developer", "backups", "audit"),
                response.sections().stream().map(NavigationService.NavigationItem::id).toList());
        assertEquals(java.util.Set.of(
                PermissionCodes.Identity.USER_READ,
                PermissionCodes.Developer.MODEL_READ,
                PermissionCodes.Audit.EVENT_READ), response.grantedPermissionCodes());
    }

    @Test
    void keepsSelfServiceSecurityAndOverviewButHidesUnpermittedAdminAreas() {
        NavigationService.NavigationResponse response = service.currentNavigation();

        assertEquals(java.util.List.of("overview", "security", "backups"),
                response.sections().stream().map(NavigationService.NavigationItem::id).toList());
        assertEquals(java.util.Set.of(), response.grantedPermissionCodes());
    }

    @Test
    void identitySectionCanBeOpenedByDepartmentOrPositionReadWithoutUserRead() {
        when(authorization.hasCurrentUserPermission(PermissionCodes.Identity.DEPARTMENT_READ)).thenReturn(true);

        NavigationService.NavigationResponse response = service.currentNavigation();

        assertEquals(true, response.sections().stream().anyMatch(item -> item.id().equals("identity")));
    }
}
