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
        when(authorization.currentUserPermissions(org.mockito.ArgumentMatchers.anyCollection()))
                .thenReturn(java.util.Set.of(
                        PermissionCodes.Identity.USER_READ,
                        PermissionCodes.Developer.MODEL_READ,
                        PermissionCodes.Audit.EVENT_READ));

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
        when(authorization.currentUserPermissions(org.mockito.ArgumentMatchers.anyCollection()))
                .thenReturn(java.util.Set.of());

        NavigationService.NavigationResponse response = service.currentNavigation();

        assertEquals(java.util.List.of("overview", "security", "backups"),
                response.sections().stream().map(NavigationService.NavigationItem::id).toList());
        assertEquals(java.util.Set.of(), response.grantedPermissionCodes());
    }

    @Test
    void identitySectionCanBeOpenedByDepartmentReadWithoutUserRead() {
        when(authorization.currentUserPermissions(org.mockito.ArgumentMatchers.anyCollection()))
                .thenReturn(java.util.Set.of(PermissionCodes.Identity.DEPARTMENT_READ));

        NavigationService.NavigationResponse response = service.currentNavigation();

        assertEquals(true, response.sections().stream().anyMatch(item -> item.id().equals("identity")));
    }
}
