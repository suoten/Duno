package io.duno.server.navigation;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.IdentityAccessDeniedException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Database-backed menu catalog with server-side permission filtering and audited writes. */
@Service
public class MenuCatalogService {
    private static final Pattern CODE = Pattern.compile("[a-z][a-z0-9_.-]{1,63}");
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;

    public MenuCatalogService(JdbcTemplate jdbc, PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    @Transactional(readOnly = true)
    public MenuCatalog visibleMenus() {
        List<MenuRecord> active = jdbc.query("""
                SELECT m.id, m.menu_code, m.parent_id, m.menu_label, m.icon_code, m.page_key,
                       p.component_key, p.model_id, p.route_path, m.required_permission_code, m.sort_order, m.status, m.row_version,
                       m.permission_match_mode,
                       COALESCE((SELECT string_agg(r.permission_code, ',' ORDER BY r.permission_code)
                                   FROM duno_menu_permission_requirement r WHERE r.menu_id = m.id), '') AS required_permission_codes
                  FROM duno_menu_item m
                  JOIN duno_page_registry p ON p.page_key = m.page_key AND p.status = 'ACTIVE'
                 WHERE m.status = 'ACTIVE'
                 ORDER BY m.sort_order, m.id
                """, (rs, n) -> mapMenuRecord(rs));
        Set<String> granted = authorization.currentUserPermissions();
        Map<Long, MenuRecord> byId = new HashMap<>();
        active.forEach(item -> byId.put(item.id(), item));
        Set<Long> visibleIds = new HashSet<>();
        Set<Long> visiting = new HashSet<>();
        List<NavigationService.NavigationItem> items = new ArrayList<>();
        for (MenuRecord item : active) {
            if (isVisible(item, byId, granted, visibleIds, visiting)) {
                items.add(new NavigationService.NavigationItem(item.code(), item.label(), item.icon(),
                        item.pageKey(), item.componentKey(), item.modelId(), item.routePath(), item.parentId(), item.sortOrder()));
            }
        }
        return new MenuCatalog(List.copyOf(items), granted);
    }

    private boolean isVisible(MenuRecord item, Map<Long, MenuRecord> byId, Set<String> granted,
                               Set<Long> visible, Set<Long> visiting) {
        if (visible.contains(item.id())) return true;
        if (!visiting.add(item.id())) return false;
        List<String> requirements = item.requiredPermissionCodes();
        boolean permitted = requirements.isEmpty()
                || ("ALL".equals(item.permissionMatchMode())
                    ? granted.containsAll(requirements)
                    : requirements.stream().anyMatch(granted::contains));
        boolean parentVisible = item.parentId() == null;
        if (item.parentId() != null) {
            MenuRecord parent = byId.get(item.parentId());
            parentVisible = parent != null && isVisible(parent, byId, granted, visible, visiting);
        }
        visiting.remove(item.id());
        if (permitted && parentVisible) visible.add(item.id());
        return visible.contains(item.id());
    }

    @Transactional(readOnly = true)
    public List<MenuRecord> listAll() {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.MENU_READ);
        return queryAllRecords();
    }

    private List<MenuRecord> queryAllRecords() {
        return jdbc.query("""
                SELECT m.id, m.menu_code, m.parent_id, m.menu_label, m.icon_code, m.page_key,
                       p.component_key, p.model_id, p.route_path, m.required_permission_code, m.sort_order, m.status, m.row_version,
                       m.permission_match_mode,
                       COALESCE((SELECT string_agg(r.permission_code, ',' ORDER BY r.permission_code)
                                   FROM duno_menu_permission_requirement r WHERE r.menu_id = m.id), '') AS required_permission_codes
                  FROM duno_menu_item m
                  JOIN duno_page_registry p ON p.page_key = m.page_key
                 ORDER BY m.sort_order, m.id
                """, (rs, n) -> mapMenuRecord(rs));
    }

    @Transactional
    public MenuRecord create(MenuWrite body) {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.MENU_MANAGE);
        lockMenuCatalog();
        validate(body);
        List<String> requirements = permissionCodes(body);
        validatePermissionReferences(requirements, body.permissionMatchMode());
        Long parentId = resolveParent(body.parentCode(), null);
        String actor = actorName();
        Long id = jdbc.queryForObject("""
                INSERT INTO duno_menu_item
                    (menu_code, parent_id, menu_label, icon_code, page_key,
                     required_permission_code, permission_match_mode, sort_order)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, body.code(), parentId, body.label().trim(), body.icon(),
                body.pageKey(), requirements.isEmpty() ? null : requirements.get(0),
                body.permissionMatchMode(), body.sortOrder());
        replacePermissionRequirements(id, requirements);
        audit(actor, "MENU_ITEM_CREATED", body.code(), requirements, body.permissionMatchMode());
        return findById(id);
    }

    @Transactional
    public MenuRecord update(String menuCode, long expectedVersion, MenuWrite body) {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.MENU_MANAGE);
        lockMenuCatalog();
        validate(body);
        List<String> requirements = permissionCodes(body);
        validatePermissionReferences(requirements, body.permissionMatchMode());
        if (menuCode == null || !CODE.matcher(menuCode).matches()) throw new IllegalArgumentException("菜单编码无效");
        if (!menuCode.equals(body.code())) throw new IllegalArgumentException("更新请求不能修改菜单编码");
        Long currentId = findId(menuCode);
        Long parentId = resolveParent(body.parentCode(), currentId);
        int changed = jdbc.update("""
                UPDATE duno_menu_item
                   SET parent_id = ?, menu_label = ?, icon_code = ?, page_key = ?,
                       required_permission_code = ?, permission_match_mode = ?, sort_order = ?,
                       row_version = row_version + 1, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND row_version = ?
                """, parentId, body.label().trim(), body.icon(), body.pageKey(),
                requirements.isEmpty() ? null : requirements.get(0), body.permissionMatchMode(),
                body.sortOrder(), currentId, expectedVersion);
        if (changed != 1) throw new IllegalStateException("菜单已被其他管理员修改，请刷新后重试");
        replacePermissionRequirements(currentId, requirements);
        audit(actorName(), "MENU_ITEM_UPDATED", menuCode, requirements, body.permissionMatchMode());
        return findById(currentId);
    }

    @Transactional
    public MenuRecord changeStatus(String menuCode, long expectedVersion, String status) {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.MENU_MANAGE);
        lockMenuCatalog();
        if (!Set.of("ACTIVE", "DISABLED").contains(status)) throw new IllegalArgumentException("菜单状态无效");
        Long id = findId(menuCode);
        if ("DISABLED".equals(status)) {
            Integer activeChildren = jdbc.queryForObject("""
                    WITH RECURSIVE descendants(id) AS (
                        SELECT id FROM duno_menu_item WHERE parent_id = ?
                        UNION ALL
                        SELECT child.id FROM duno_menu_item child
                        JOIN descendants parent ON child.parent_id = parent.id
                    )
                    SELECT COUNT(*) FROM descendants d
                    JOIN duno_menu_item child ON child.id = d.id
                    WHERE child.status = 'ACTIVE'
                    """, Integer.class, id);
            if (activeChildren != null && activeChildren > 0) {
                throw new IllegalArgumentException("请先停用该菜单下的启用子菜单，再停用父级菜单");
            }
        } else {
            Integer registeredPage = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM duno_page_registry
                     WHERE page_key = (SELECT page_key FROM duno_menu_item WHERE id = ?)
                       AND status = 'ACTIVE'
                    """, Integer.class, id);
            if (registeredPage == null || registeredPage != 1) {
                throw new IllegalArgumentException("页面未注册或已停用，不能启用菜单");
            }
            Long parentId = jdbc.queryForObject(
                    "SELECT parent_id FROM duno_menu_item WHERE id = ?",
                    (rs, n) -> (Long) rs.getObject(1), id);
            if (parentId != null) {
                String parentStatus = jdbc.queryForObject(
                        "SELECT status FROM duno_menu_item WHERE id = ?", String.class, parentId);
                if (!"ACTIVE".equals(parentStatus)) {
                    throw new IllegalArgumentException("父级菜单未启用，不能单独启用该子菜单");
                }
            }
        }
        int changed = jdbc.update("""
                UPDATE duno_menu_item
                   SET status = ?, row_version = row_version + 1, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND row_version = ?
                """, status, id, expectedVersion);
        if (changed != 1) throw new IllegalStateException("菜单已被其他管理员修改，请刷新后重试");
        audit(actorName(), status.equals("ACTIVE") ? "MENU_ITEM_ENABLED" : "MENU_ITEM_DISABLED", menuCode);
        return findById(id);
    }

    @Transactional
    public MenuRecord moveSibling(String menuCode, long expectedVersion, String direction) {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.MENU_MANAGE);
        lockMenuCatalog();
        if (!Set.of("UP", "DOWN").contains(direction)) throw new IllegalArgumentException("排序方向无效");
        List<MenuRecord> all = queryAllRecords();
        MenuRecord current = all.stream().filter(item -> item.code().equals(menuCode)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("菜单不存在"));
        if (current.version() != expectedVersion) throw new IllegalStateException("菜单已被其他管理员修改，请刷新后重试");
        List<MenuRecord> siblings = all.stream()
                .filter(item -> java.util.Objects.equals(item.parentId(), current.parentId()))
                .sorted(java.util.Comparator.comparingInt(MenuRecord::sortOrder).thenComparingLong(MenuRecord::id))
                .toList();
        int index = siblings.indexOf(current);
        int targetIndex = direction.equals("UP") ? index - 1 : index + 1;
        if (targetIndex < 0 || targetIndex >= siblings.size()) return current;
        List<MenuRecord> reordered = new ArrayList<>(siblings);
        reordered.remove(index);
        reordered.add(targetIndex, current);
        for (int position = 0; position < reordered.size(); position++) {
            MenuRecord sibling = reordered.get(position);
            int normalizedOrder = position * 10;
            if (sibling.sortOrder() == normalizedOrder) continue;
            int changed = jdbc.update("""
                    UPDATE duno_menu_item SET sort_order = ?, row_version = row_version + 1,
                           updated_at = CURRENT_TIMESTAMP
                     WHERE id = ? AND row_version = ?
                    """, normalizedOrder, sibling.id(), sibling.version());
            if (changed != 1) throw new IllegalStateException("同级菜单已被其他管理员修改，请刷新后重试");
        }
        audit(actorName(), "MENU_ITEM_REORDERED", menuCode);
        return findById(current.id());
    }

    private void lockMenuCatalog() {
        // Serialize hierarchy mutations so concurrent parent changes cannot create cycles.
        jdbc.execute("SELECT pg_advisory_xact_lock(108, 1)");
    }

    private List<String> permissionCodes(MenuWrite body) {
        if (body.requiredPermissionCodes() != null) {
            return body.requiredPermissionCodes().stream().filter(code -> code != null && !code.isBlank())
                    .map(String::trim).distinct().sorted().toList();
        }
        return body.requiredPermissionCode() == null || body.requiredPermissionCode().isBlank()
                ? List.of() : List.of(body.requiredPermissionCode().trim());
    }

    private void validatePermissionReferences(List<String> codes, String matchMode) {
        if (matchMode == null || !Set.of("ANY", "ALL").contains(matchMode)) throw new IllegalArgumentException("权限匹配模式无效");
        if (codes.size() > 20) throw new IllegalArgumentException("单个菜单最多配置20项权限");
        if (!codes.isEmpty()) {
            String placeholders = String.join(",", java.util.Collections.nCopies(codes.size(), "?"));
            Integer found = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM duno_permission WHERE permission_code IN (" + placeholders + ")",
                    Integer.class, codes.toArray());
            if (found == null || found != codes.size()) throw new IllegalArgumentException("菜单所需权限编码包含不存在的项目");
        }
    }

    private void replacePermissionRequirements(long menuId, List<String> codes) {
        jdbc.update("DELETE FROM duno_menu_permission_requirement WHERE menu_id = ?", menuId);
        for (String code : codes) {
            jdbc.update("INSERT INTO duno_menu_permission_requirement(menu_id, permission_code) VALUES (?, ?)",
                    menuId, code);
        }
    }

    private MenuRecord mapMenuRecord(java.sql.ResultSet rs) throws java.sql.SQLException {
        String joined = rs.getString("required_permission_codes");
        List<String> codes = joined == null || joined.isBlank() ? List.of() : List.of(joined.split(","));
        return new MenuRecord(rs.getLong("id"), rs.getString("menu_code"),
                (Long) rs.getObject("parent_id"), rs.getString("menu_label"), rs.getString("icon_code"),
                rs.getString("page_key"), rs.getString("component_key"), (Long) rs.getObject("model_id"), rs.getString("route_path"), rs.getString("required_permission_code"), codes,
                rs.getString("permission_match_mode"), rs.getInt("sort_order"),
                rs.getString("status"), rs.getLong("row_version"));
    }

    private Long resolveParent(String parentCode, Long currentId) {
        if (parentCode == null || parentCode.isBlank()) return null;
        Long parentId = findId(parentCode);
        String parentStatus = jdbc.queryForObject(
                "SELECT status FROM duno_menu_item WHERE id = ?", String.class, parentId);
        if (!"ACTIVE".equals(parentStatus)) throw new IllegalArgumentException("父级菜单必须处于启用状态");
        if (currentId != null && parentId.equals(currentId)) throw new IllegalArgumentException("菜单不能将自身设为父级");
        Long cursor = parentId;
        Set<Long> visited = new HashSet<>();
        while (cursor != null && visited.add(cursor)) {
            if (currentId != null && cursor.equals(currentId)) throw new IllegalArgumentException("菜单层级不能形成循环");
            cursor = jdbc.queryForObject("SELECT parent_id FROM duno_menu_item WHERE id = ?",
                    (rs, n) -> (Long) rs.getObject(1), cursor);
        }
        if (cursor != null) throw new IllegalStateException("现有菜单层级包含循环，拒绝修改");
        return parentId;
    }

    private void validate(MenuWrite body) {
        if (body == null || body.code() == null || !CODE.matcher(body.code()).matches()) throw new IllegalArgumentException("菜单编码无效");
        if (body.label() == null || body.label().isBlank() || body.label().length() > 128) throw new IllegalArgumentException("菜单名称无效");
        if (body.icon() == null || body.icon().length() > 64) throw new IllegalArgumentException("菜单图标编码无效");
        if (body.pageKey() == null || body.pageKey().isBlank()) throw new IllegalArgumentException("页面标识无效");
        List<String> modelCodes = jdbc.query("""
                SELECT model.model_code
                  FROM duno_page_registry page
                  LEFT JOIN duno_data_model model ON model.id = page.model_id
                 WHERE page.page_key = ? AND page.status = 'ACTIVE'
                """, (rs, n) -> rs.getString(1), body.pageKey());
        if (modelCodes.isEmpty()) {
            throw new IllegalArgumentException("页面标识尚未注册或已停用");
        }
        if (modelCodes.get(0) != null) {
            String modelRead = PermissionCodes.DataModel.permissionCode(
                    modelCodes.get(0), PermissionCodes.DataModel.Action.READ);
            List<String> configured = permissionCodes(body);
            if (!"ALL".equals(body.permissionMatchMode())
                    || !configured.contains(PermissionCodes.Developer.MODEL_READ)
                    || !configured.contains(modelRead)) {
                throw new IllegalArgumentException("模型业务数据菜单必须使用 ALL 模式，同时要求 developer.model.read 和模型 READ 权限");
            }
        }
        if (body.sortOrder() < 0 || body.sortOrder() > 100000) throw new IllegalArgumentException("菜单排序值无效");
        if (body.requiredPermissionCode() != null && body.requiredPermissionCode().isBlank()) throw new IllegalArgumentException("权限编码无效");
    }

    private Long findId(String code) {
        try {
            return jdbc.queryForObject("SELECT id FROM duno_menu_item WHERE menu_code = ?", Long.class, code);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("菜单不存在");
        }
    }

    private MenuRecord findById(long id) {
        return jdbc.queryForObject("""
                SELECT m.id, m.menu_code, m.parent_id, m.menu_label, m.icon_code, m.page_key,
                       p.component_key, p.model_id, p.route_path, m.required_permission_code, m.sort_order, m.status, m.row_version,
                       m.permission_match_mode,
                       COALESCE((SELECT string_agg(r.permission_code, ',' ORDER BY r.permission_code)
                                   FROM duno_menu_permission_requirement r WHERE r.menu_id = m.id), '') AS required_permission_codes
                  FROM duno_menu_item m JOIN duno_page_registry p ON p.page_key = m.page_key WHERE m.id = ?
                """, (rs, n) -> mapMenuRecord(rs), id);
    }

    private void audit(String actorName, String event, String menuCode,
                        List<String> requirements, String matchMode) {
        Long actorId = jdbc.queryForObject("SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                Long.class, actorName);
        String codes = String.join(",", requirements);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, detail_json)
                VALUES (?, ?, jsonb_build_object(
                    'menuCode', ?, 'requiredPermissionCodes',
                    to_jsonb(string_to_array(NULLIF(?, ''), ',')),
                    'permissionMatchMode', ?))
                """, event, actorId, menuCode, codes, matchMode);
    }

    private void audit(String actorName, String event, String menuCode) {
        Long actorId = jdbc.queryForObject("SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                Long.class, actorName);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, detail_json)
                VALUES (?, ?, jsonb_build_object('menuCode', ?))
                """, event, actorId, menuCode);
    }

    private static String actorName() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth.getName() == null
                || auth.getName().isBlank() || "anonymousUser".equals(auth.getName())) {
            throw new IdentityAccessDeniedException("需要有效的登录身份");
        }
        return auth.getName();
    }

    public record MenuWrite(String code, String parentCode, String label, String icon,
                            String pageKey, String requiredPermissionCode,
                            List<String> requiredPermissionCodes, String permissionMatchMode, int sortOrder) {
        public MenuWrite(String code, String parentCode, String label, String icon,
                         String pageKey, String requiredPermissionCode, int sortOrder) {
            this(code, parentCode, label, icon, pageKey, requiredPermissionCode, null, "ANY", sortOrder);
        }
    }
    public record MenuRecord(long id, String code, Long parentId, String label, String icon,
                             String pageKey, String componentKey, Long modelId, String routePath,
                             String requiredPermissionCode, List<String> requiredPermissionCodes,
                             String permissionMatchMode, int sortOrder, String status, long version) {
        public MenuRecord(long id, String code, Long parentId, String label, String icon,
                          String pageKey, String componentKey, Long modelId, String requiredPermissionCode,
                          List<String> requiredPermissionCodes, String permissionMatchMode,
                          int sortOrder, String status, long version) {
            this(id, code, parentId, label, icon, pageKey, componentKey, modelId, null, requiredPermissionCode,
                    requiredPermissionCodes, permissionMatchMode, sortOrder, status, version);
        }
        public MenuRecord(long id, String code, Long parentId, String label, String icon,
                          String pageKey, String componentKey, String requiredPermissionCode,
                          List<String> requiredPermissionCodes, String permissionMatchMode,
                          int sortOrder, String status, long version) {
            this(id, code, parentId, label, icon, pageKey, componentKey, null, null, requiredPermissionCode,
                    requiredPermissionCodes, permissionMatchMode, sortOrder, status, version);
        }
        public MenuRecord(long id, String code, Long parentId, String label, String icon,
                          String pageKey, String requiredPermissionCode, List<String> requiredPermissionCodes,
                          String permissionMatchMode, int sortOrder, String status, long version) {
            this(id, code, parentId, label, icon, pageKey, pageKey, null, null, requiredPermissionCode,
                    requiredPermissionCodes, permissionMatchMode, sortOrder, status, version);
        }
        public MenuRecord(long id, String code, Long parentId, String label, String icon,
                          String pageKey, String requiredPermissionCode, int sortOrder,
                          String status, long version) {
            this(id, code, parentId, label, icon, pageKey, pageKey, null, null, requiredPermissionCode,
                    requiredPermissionCode == null ? List.of() : List.of(requiredPermissionCode),
                    "ANY", sortOrder, status, version);
        }
    }
    public record MenuCatalog(List<NavigationService.NavigationItem> sections, Set<String> grantedPermissionCodes) { }
}
