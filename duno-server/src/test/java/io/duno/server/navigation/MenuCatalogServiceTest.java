package io.duno.server.navigation;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.mockito.ArgumentMatchers;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class MenuCatalogServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final MenuCatalogService service = new MenuCatalogService(jdbc, authorization);

    @Test
    void hidesMenuAndDescendantsWhenParentPermissionIsMissing() {
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<MenuCatalogService.MenuRecord>>any())).thenReturn(List.of(
                menu(2, "child", 1L, null, 10),
                menu(1, "parent", null, PermissionCodes.Security.ROLE_READ, 20)));
        when(authorization.currentUserPermissions()).thenReturn(Set.of());

        MenuCatalogService.MenuCatalog result = service.visibleMenus();

        assertEquals(List.of(), result.sections());
    }

    @Test
    void keepsChildVisibleWhenParentGrantExistsEvenIfChildSortsFirst() {
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<MenuCatalogService.MenuRecord>>any())).thenReturn(List.of(
                menu(2, "child", 1L, null, 10),
                menu(1, "parent", null, PermissionCodes.Security.ROLE_READ, 20)));
        when(authorization.currentUserPermissions())
                .thenReturn(Set.of(PermissionCodes.Security.ROLE_READ));

        MenuCatalogService.MenuCatalog result = service.visibleMenus();

        assertEquals(List.of("child", "parent"),
                result.sections().stream().map(NavigationService.NavigationItem::id).toList());
    }

    @Test
    void navigationCarriesInternalRouteAndModelBindingWithoutPageAdminAccess() {
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<MenuCatalogService.MenuRecord>>any()))
                .thenReturn(List.of(new MenuCatalogService.MenuRecord(9, "customer-data", null,
                        "客户数据", "table", "customer-page", "model-records", 42L,
                        "/app/customer-data", null, List.of(), "ANY", 10, "ACTIVE", 0)));
        when(authorization.currentUserPermissions()).thenReturn(Set.of());

        NavigationService.NavigationItem item = service.visibleMenus().sections().get(0);

        assertEquals("/app/customer-data", item.routePath());
        assertEquals(42L, item.modelId());
    }

    @Test
    void anyModeShowsMenuWhenOneRequiredPermissionIsGranted() {
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<MenuCatalogService.MenuRecord>>any()))
                .thenReturn(List.of(menuWithRequirements(3, "reports-any", List.of(
                        PermissionCodes.Security.ROLE_READ, PermissionCodes.Security.ROLE_MANAGE), "ANY")));
        when(authorization.currentUserPermissions()).thenReturn(Set.of(PermissionCodes.Security.ROLE_READ));

        MenuCatalogService.MenuCatalog result = service.visibleMenus();

        assertEquals(List.of("reports-any"),
                result.sections().stream().map(NavigationService.NavigationItem::id).toList());
    }

    @Test
    void allModeHidesMenuUntilEveryRequiredPermissionIsGranted() {
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<MenuCatalogService.MenuRecord>>any()))
                .thenReturn(List.of(menuWithRequirements(4, "reports-all", List.of(
                        PermissionCodes.Security.ROLE_READ, PermissionCodes.Security.ROLE_MANAGE), "ALL")));
        when(authorization.currentUserPermissions()).thenReturn(Set.of(PermissionCodes.Security.ROLE_READ));

        MenuCatalogService.MenuCatalog result = service.visibleMenus();

        assertEquals(List.of(), result.sections());
    }

    @Test
    void allModeShowsMenuOnlyWhenEveryRequiredPermissionIsGranted() {
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<MenuCatalogService.MenuRecord>>any()))
                .thenReturn(List.of(menuWithRequirements(5, "reports-all", List.of(
                        PermissionCodes.Security.ROLE_READ, PermissionCodes.Security.ROLE_MANAGE), "ALL")));
        when(authorization.currentUserPermissions()).thenReturn(Set.of(
                PermissionCodes.Security.ROLE_READ, PermissionCodes.Security.ROLE_MANAGE));

        MenuCatalogService.MenuCatalog result = service.visibleMenus();

        assertEquals(List.of("reports-all"),
                result.sections().stream().map(NavigationService.NavigationItem::id).toList());
    }

    @Test
    void modelRecordMenuRequiresAllModeAndBothModelReadPermissions() {
        when(jdbc.query(contains("FROM duno_page_registry page"),
                ArgumentMatchers.<RowMapper<String>>any(), eq("customer_page")))
                .thenReturn(List.of("customer_profile"));
        String modelRead = PermissionCodes.DataModel.permissionCode(
                "customer_profile", PermissionCodes.DataModel.Action.READ);

        assertThrows(IllegalArgumentException.class, () -> service.create(
                new MenuCatalogService.MenuWrite("customer_menu", null, "客户", "table",
                        "customer_page", null,
                        List.of(PermissionCodes.Developer.MODEL_READ, modelRead), "ANY", 10)));
        assertThrows(IllegalArgumentException.class, () -> service.create(
                new MenuCatalogService.MenuWrite("customer_menu", null, "客户", "table",
                        "customer_page", null,
                        List.of(PermissionCodes.Developer.MODEL_READ), "ALL", 10)));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void refusesToDisableParentWhileAnyActiveDescendantRemains() {
        when(jdbc.queryForObject(contains("SELECT id FROM duno_menu_item WHERE menu_code"),
                eq(Long.class), eq("parent"))).thenReturn(1L);
        when(jdbc.queryForObject(contains("WITH RECURSIVE descendants"),
                eq(Integer.class), eq(1L))).thenReturn(1);

        assertThrows(IllegalArgumentException.class,
                () -> service.changeStatus("parent", 0, "DISABLED"));
    }

    private MenuCatalogService.MenuRecord menuWithRequirements(long id, String code,
                                                                 List<String> requirements, String mode) {
        return new MenuCatalogService.MenuRecord(id, code, null, code, "icon", code, null,
                requirements, mode, 10, "ACTIVE", 0);
    }

    private MenuCatalogService.MenuRecord menu(long id, String code, Long parentId,
                                                String permission, int order) {
        return new MenuCatalogService.MenuRecord(id, code, parentId, code, "icon",
                code, permission, order, "ACTIVE", 0);
    }
}
