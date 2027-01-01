package io.duno.server.navigation;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

/** Server-authoritative navigation projection over the configurable menu catalog. */
@Service
public class NavigationService {
    private final MenuCatalogService menus;

    public NavigationService(MenuCatalogService menus) {
        this.menus = menus;
    }

    @Transactional(readOnly = true)
    public NavigationResponse currentNavigation() {
        MenuCatalogService.MenuCatalog catalog = menus.visibleMenus();
        return new NavigationResponse(catalog.sections(), catalog.grantedPermissionCodes());
    }

    public record NavigationItem(String id, String label, String icon, String pageKey,
                                 String componentKey, Long modelId, String routePath,
                                 Long parentId, int sortOrder) {
        public NavigationItem(String id, String label, String icon, String pageKey,
                              String componentKey, Long modelId, Long parentId, int sortOrder) {
            this(id, label, icon, pageKey, componentKey, modelId, null, parentId, sortOrder);
        }
        public NavigationItem(String id, String label, String icon, String pageKey,
                              String componentKey, Long parentId, int sortOrder) {
            this(id, label, icon, pageKey, componentKey, null, null, parentId, sortOrder);
        }
        public NavigationItem(String id, String label, String icon, String pageKey,
                              Long parentId, int sortOrder) {
            this(id, label, icon, pageKey, pageKey, null, null, parentId, sortOrder);
        }
    }
    public record NavigationResponse(List<NavigationItem> sections, Set<String> grantedPermissionCodes) { }
}
