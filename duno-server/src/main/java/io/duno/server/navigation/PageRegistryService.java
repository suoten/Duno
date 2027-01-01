package io.duno.server.navigation;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.IdentityAccessDeniedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Registry for internal routes backed only by components bundled with the application. */
@Service
public class PageRegistryService {
    private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9_-]{1,63}");
    private static final Pattern ROUTE = Pattern.compile("/app/[a-z][a-z0-9/_-]{1,140}");
    private static final Set<String> COMPONENTS =
            Set.of("overview", "identity", "security", "developer", "backups", "audit", "model-records");

    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;

    public PageRegistryService(JdbcTemplate jdbc, PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    @Transactional(readOnly = true)
    public List<PageRecord> list() {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.MENU_READ);
        return jdbc.query("""
                SELECT page_key, route_path, component_key, model_id, page_label, status, row_version
                  FROM duno_page_registry ORDER BY page_key
                """, (rs, n) -> new PageRecord(rs.getString("page_key"), rs.getString("route_path"),
                rs.getString("component_key"), (Long) rs.getObject("model_id"), rs.getString("page_label"), rs.getString("status"),
                rs.getLong("row_version")));
    }

    @Transactional
    public PageRecord create(PageWrite body) {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.MENU_MANAGE);
        lockPageMenuCatalog();
        validate(body);
        String actor = actorName();
        jdbc.update("""
                INSERT INTO duno_page_registry(page_key, route_path, component_key, model_id, page_label)
                VALUES (?, ?, ?, ?, ?)
                """, body.pageKey(), body.routePath(), body.componentKey(), body.modelId(), body.label().trim());
        audit(actor, "PAGE_REGISTRY_CREATED", body.pageKey(), body.routePath(), body.componentKey());
        return find(body.pageKey());
    }

    @Transactional
    public PageRecord update(String pageKey, long expectedVersion, PageUpdate body) {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.MENU_MANAGE);
        lockPageMenuCatalog();
        if (pageKey == null || !KEY.matcher(pageKey).matches()) throw new IllegalArgumentException("页面标识无效");
        if (body == null) throw new IllegalArgumentException("页面更新内容不能为空");
        validateRoute(body.routePath());
        if (body.label() == null || body.label().isBlank() || body.label().length() > 128) {
            throw new IllegalArgumentException("页面名称无效");
        }
        int changed = jdbc.update("""
                UPDATE duno_page_registry
                   SET route_path = ?, page_label = ?, row_version = row_version + 1,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE page_key = ? AND row_version = ? AND status = 'ACTIVE'
                """, body.routePath(), body.label().trim(), pageKey, expectedVersion);
        if (changed != 1) throw new IllegalStateException("页面已被修改或停用，请刷新后重试");
        audit(actorName(), "PAGE_REGISTRY_UPDATED", pageKey, body.routePath(), null);
        return find(pageKey);
    }

    @Transactional
    public PageRecord changeStatus(String pageKey, long expectedVersion, String status) {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.MENU_MANAGE);
        lockPageMenuCatalog();
        if (!Set.of("ACTIVE", "DISABLED").contains(status)) throw new IllegalArgumentException("页面状态无效");
        if ("DISABLED".equals(status)) {
            Integer references = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM duno_menu_item
                     WHERE page_key = ? AND status = 'ACTIVE'
                    """, Integer.class, pageKey);
            if (references != null && references > 0) {
                throw new IllegalArgumentException("仍有启用菜单引用该页面，请先停用相关菜单");
            }
        }
        int changed = jdbc.update("""
                UPDATE duno_page_registry
                   SET status = ?, row_version = row_version + 1, updated_at = CURRENT_TIMESTAMP
                 WHERE page_key = ? AND row_version = ?
                """, status, pageKey, expectedVersion);
        if (changed != 1) throw new IllegalStateException("页面已被其他管理员修改，请刷新后重试");
        audit(actorName(), "ACTIVE".equals(status) ? "PAGE_REGISTRY_ENABLED" : "PAGE_REGISTRY_DISABLED",
                pageKey, null, null);
        return find(pageKey);
    }

    private void lockPageMenuCatalog() {
        jdbc.execute("SELECT pg_advisory_xact_lock(108, 1)");
    }

    private void validate(PageWrite body) {
        if (body == null || body.pageKey() == null || !KEY.matcher(body.pageKey()).matches()) {
            throw new IllegalArgumentException("页面标识无效");
        }
        validateRoute(body.routePath());
        if (!COMPONENTS.contains(body.componentKey())) throw new IllegalArgumentException("页面组件不在安全白名单中");
        if ("model-records".equals(body.componentKey())) {
            authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
            if (body.modelId() == null || body.modelId() < 1) {
                throw new IllegalArgumentException("模型数据页面必须绑定有效模型");
            }
            Integer published = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM duno_data_model
                     WHERE id = ? AND published_version > 0
                    """, Integer.class, body.modelId());
            if (published == null || published != 1) {
                throw new IllegalArgumentException("只能为至少发布过一个版本的数据模型注册业务数据页面");
            }
        } else if (body.modelId() != null) {
            throw new IllegalArgumentException("只有 model-records 页面组件可以绑定数据模型");
        }
        if (body.label() == null || body.label().isBlank() || body.label().length() > 128) {
            throw new IllegalArgumentException("页面名称无效");
        }
    }

    private void validateRoute(String route) {
        if (route == null || !ROUTE.matcher(route).matches() || route.contains("//")
                || route.contains("..") || route.contains("%") || route.contains("?")
                || route.contains("#") || route.contains("\\") || route.contains(":")) {
            throw new IllegalArgumentException("路由必须是安全的站内 /app 路径");
        }
    }

    private PageRecord find(String key) {
        return jdbc.queryForObject("""
                SELECT page_key, route_path, component_key, model_id, page_label, status, row_version
                  FROM duno_page_registry WHERE page_key = ?
                """, (rs, n) -> new PageRecord(rs.getString("page_key"), rs.getString("route_path"),
                rs.getString("component_key"), (Long) rs.getObject("model_id"), rs.getString("page_label"),
                rs.getString("status"), rs.getLong("row_version")), key);
    }

    private void audit(String actorName, String event, String key, String route, String component) {
        Long actorId = jdbc.queryForObject(
                "SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'", Long.class, actorName);
        jdbc.update("""
                INSERT INTO duno_security_event(event_type, actor_user_id, detail_json)
                VALUES (?, ?, jsonb_build_object('pageKey', ?, 'routePath', ?, 'componentKey', ?))
                """, event, actorId, key, route, component);
    }

    private static String actorName() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth.getName() == null
                || auth.getName().isBlank() || "anonymousUser".equals(auth.getName())) {
            throw new IdentityAccessDeniedException("需要有效的登录身份");
        }
        return auth.getName();
    }

    public record PageWrite(String pageKey, String routePath, String componentKey, Long modelId, String label) {
        public PageWrite(String pageKey, String routePath, String componentKey, String label) {
            this(pageKey, routePath, componentKey, null, label);
        }
    }
    public record PageUpdate(String routePath, String label) { }
    public record PageRecord(String pageKey, String routePath, String componentKey, Long modelId,
                             String label, String status, long version) {
        public PageRecord(String pageKey, String routePath, String componentKey,
                          String label, String status, long version) {
            this(pageKey, routePath, componentKey, null, label, status, version);
        }
    }
}
