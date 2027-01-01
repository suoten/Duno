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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MenuCatalogServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final MenuCatalogService service = new MenuCatalogService(jdbc, authorization);

    @Test
    void hidesMenuAndDescendantsWhenParentPermissionIsMissing() {
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<MenuCatalogService.MenuRecord>>any())).thenReturn(List.of(
                menu(2, "child", 1L, null, 10),
                menu(1, "parent", null, PermissionCodes.Security.ROLE_READ, 20)));
        when(authorization.currentUserPermissions(any())).thenReturn(Set.of());

        MenuCatalogService.MenuCatalog result = service.visibleMenus();

        assertEquals(List.of(), result.sections());
    }

    @Test
    void keepsChildVisibleWhenParentGrantExistsEvenIfChildSortsFirst() {
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<MenuCatalogService.MenuRecord>>any())).thenReturn(List.of(
                menu(2, "child", 1L, null, 10),
                menu(1, "parent", null, PermissionCodes.Security.ROLE_READ, 20)));
        when(authorization.currentUserPermissions(any()))
                .thenReturn(Set.of(PermissionCodes.Security.ROLE_READ));

        MenuCatalogService.MenuCatalog result = service.visibleMenus();

        assertEquals(List.of("child", "parent"),
                result.sections().stream().map(NavigationService.NavigationItem::id).toList());
    }

    private MenuCatalogService.MenuRecord menu(long id, String code, Long parentId,
                                                String permission, int order) {
        return new MenuCatalogService.MenuRecord(id, code, parentId, code, "icon",
                code, permission, order, "ACTIVE", 0);
    }
}
