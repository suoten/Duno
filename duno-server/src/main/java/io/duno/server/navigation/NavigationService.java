package io.duno.server.navigation;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Server-authoritative navigation projection. It only controls discoverability;
 * every destination continues to enforce its own permission at the service boundary.
 */
@Service
public class NavigationService {
    private final PermissionAuthorizationService authorization;

    public NavigationService(PermissionAuthorizationService authorization) {
        this.authorization = authorization;
    }

    @Transactional(readOnly = true)
    public NavigationResponse currentNavigation() {
        Set<String> granted = new LinkedHashSet<>();
        List<String> knownPermissions = List.of(
                PermissionCodes.Identity.USER_READ,
                PermissionCodes.Identity.USER_MANAGE,
                PermissionCodes.Identity.USER_UNLOCK,
                PermissionCodes.Identity.DEPARTMENT_READ,
                PermissionCodes.Identity.DEPARTMENT_MANAGE,
                PermissionCodes.Identity.POSITION_READ,
                PermissionCodes.Identity.POSITION_MANAGE,
                PermissionCodes.Security.ROLE_READ,
                PermissionCodes.Security.ROLE_MANAGE,
                PermissionCodes.Security.PERMISSION_MANAGE,
                PermissionCodes.Developer.MODEL_READ,
                PermissionCodes.Developer.MODEL_MANAGE,
                PermissionCodes.Audit.EVENT_READ,
                PermissionCodes.Audit.EVENT_EXPORT,
                PermissionCodes.Audit.CHAIN_VERIFY);
        for (String permission : knownPermissions) {
            if (authorization.hasCurrentUserPermission(permission)) granted.add(permission);
        }

        List<NavigationItem> items = new ArrayList<>();
        items.add(new NavigationItem("overview", "总览", "◫"));
        if (hasAny(granted, PermissionCodes.Identity.USER_READ,
                PermissionCodes.Identity.DEPARTMENT_READ, PermissionCodes.Identity.POSITION_READ)) {
            items.add(new NavigationItem("identity", "身份与组织", "◎"));
        }
        // Security remains available for self-service MFA and session management.
        items.add(new NavigationItem("security", "安全策略", "◇"));
        if (hasAny(granted, PermissionCodes.Developer.MODEL_READ, PermissionCodes.Developer.MODEL_MANAGE)) {
            items.add(new NavigationItem("developer", "开发工具", "▦"));
        }
        // Backup operations have not yet been consolidated under a dedicated permission catalog.
        items.add(new NavigationItem("backups", "备份与恢复", "▤"));
        if (granted.contains(PermissionCodes.Audit.EVENT_READ)) {
            items.add(new NavigationItem("audit", "审计中心", "≋"));
        }
        return new NavigationResponse(List.copyOf(items), Set.copyOf(granted));
    }

    private boolean hasAny(Set<String> granted, String... permissions) {
        for (String permission : permissions) if (granted.contains(permission)) return true;
        return false;
    }

    public record NavigationItem(String id, String label, String icon) { }
    public record NavigationResponse(List<NavigationItem> sections, Set<String> grantedPermissionCodes) { }
}
