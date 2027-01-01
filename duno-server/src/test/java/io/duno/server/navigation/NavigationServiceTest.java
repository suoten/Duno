package io.duno.server.navigation;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NavigationServiceTest {
    private final MenuCatalogService menus = mock(MenuCatalogService.class);
    private final NavigationService service = new NavigationService(menus);

    @Test
    void returnsTheServerFilteredMenuCatalog() {
        List<NavigationService.NavigationItem> items = List.of(
                new NavigationService.NavigationItem("overview", "总览", "◫", "overview", null, 10),
                new NavigationService.NavigationItem("security", "安全策略", "◇", "security", null, 30));
        when(menus.visibleMenus()).thenReturn(new MenuCatalogService.MenuCatalog(items, Set.of()));

        NavigationService.NavigationResponse response = service.currentNavigation();

        assertEquals(items, response.sections());
        assertEquals(Set.of(), response.grantedPermissionCodes());
    }
}
