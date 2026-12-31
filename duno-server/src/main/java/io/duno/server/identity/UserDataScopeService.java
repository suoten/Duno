package io.duno.server.identity;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Resolves row-level visibility from current database grants, never from client input.
 * Multiple active role scopes are unioned. Missing scope rows fail closed to SELF.
 */
@Service
public class UserDataScopeService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;

    public UserDataScopeService(JdbcTemplate jdbc, PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    @Transactional(readOnly = true)
    public UserScope currentUserScope() {
        long actorId = currentActorId();
        Long departmentId;
        try {
            departmentId = jdbc.queryForObject(
                    "SELECT department_id FROM duno_user WHERE id = ? AND status = 'ACTIVE'",
                    Long.class, actorId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("当前账户不可用");
        }
        java.util.Map<String, Object> policy = jdbc.queryForMap("""
                SELECT COALESCE(BOOL_OR(ds.scope_type = 'ALL'), FALSE) AS can_all,
                       COALESCE(BOOL_OR(ds.scope_type = 'DEPARTMENT'), FALSE) AS can_department,
                       COALESCE(BOOL_OR(ds.scope_type = 'DEPARTMENT_TREE'), FALSE) AS can_department_tree
                  FROM duno_user_role ur
                  JOIN duno_role r ON r.id = ur.role_id AND r.status = 'ACTIVE'
                  LEFT JOIN duno_role_data_scope ds ON ds.role_id = r.id
                 WHERE ur.user_id = ?
                """, actorId);
        return new UserScope(actorId, departmentId,
                Boolean.TRUE.equals(policy.get("can_all")),
                Boolean.TRUE.equals(policy.get("can_department")),
                Boolean.TRUE.equals(policy.get("can_department_tree")));
    }

    /**
     * Enforces the current actor's row scope before a user account is mutated.
     * This must be called inside the caller's transaction.
     */
    public void requireUserWithinCurrentScope(long targetUserId) {
        if (targetUserId < 1) throw new IllegalArgumentException("用户ID必须大于0");
        UserScope scope = currentUserScope();
        Integer visible = jdbc.queryForObject("""
                WITH RECURSIVE actor_department_tree(id) AS (
                    SELECT id FROM duno_department WHERE id = ?
                    UNION
                    SELECT child.id FROM duno_department child
                    JOIN actor_department_tree parent ON child.parent_id = parent.id
                    WHERE child.status = 'ACTIVE'
                )
                SELECT COUNT(*) FROM duno_user u
                 WHERE u.id = ?
                   AND (? = TRUE OR u.id = ?
                        OR (? = TRUE AND u.department_id = ?)
                        OR (? = TRUE AND u.department_id IN (SELECT id FROM actor_department_tree)))
                """, Integer.class, scope.departmentId(), targetUserId,
                scope.all(), scope.actorId(), scope.department(), scope.departmentId(),
                scope.departmentTree());
        if (visible == null || visible != 1) {
            throw new IdentityAccessDeniedException("目标用户不在当前账户的数据范围内");
        }
    }

    /** Root department operations are reserved for actors with ALL department scope. */
    public void requireRootDepartmentManagement() {
        if (!currentUserScope().all()) {
            throw new IdentityAccessDeniedException("当前账户不能管理根级部门");
        }
    }

    /** Resolves a position's owning department on the server before enforcing its row scope. */
    public void requirePositionWithinCurrentScope(long positionId) {
        if (positionId < 1) throw new IllegalArgumentException("岗位ID必须大于0");
        Long departmentId;
        try {
            departmentId = jdbc.queryForObject(
                    "SELECT department_id FROM duno_position WHERE id = ?",
                    Long.class, positionId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("岗位不在当前账户的数据范围内");
        }
        requireDepartmentWithinCurrentScope(departmentId);
    }

    /** Restricts assignment/creation to departments visible under the current role scopes. */
    public void requireDepartmentWithinCurrentScope(Long targetDepartmentId) {
        if (targetDepartmentId == null) return;
        UserScope scope = currentUserScope();
        if (scope.all()) return;
        if (scope.department() && targetDepartmentId.equals(scope.departmentId())) return;
        if (scope.departmentTree()) {
            Integer visible = jdbc.queryForObject("""
                    WITH RECURSIVE actor_department_tree(id) AS (
                        SELECT id FROM duno_department WHERE id = ?
                        UNION
                        SELECT child.id FROM duno_department child
                        JOIN actor_department_tree parent ON child.parent_id = parent.id
                        WHERE child.status = 'ACTIVE'
                    )
                    SELECT COUNT(*) FROM actor_department_tree WHERE id = ?
                    """, Integer.class, scope.departmentId(), targetDepartmentId);
            if (visible != null && visible == 1) return;
        }
        throw new IdentityAccessDeniedException("目标部门不在当前账户的数据范围内");
    }

    @Transactional(readOnly = true)
    public RoleScope roleScope(String roleCode) {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.ROLE_READ);
        if (roleCode == null || roleCode.isBlank() || roleCode.length() > 64) {
            throw new IllegalArgumentException("角色编码无效");
        }
        return jdbc.query("""
                SELECT r.role_code, r.privileged_sod, COALESCE(ds.scope_type, 'SELF') AS scope_type
                  FROM duno_role r
                  LEFT JOIN duno_role_data_scope ds ON ds.role_id = r.id
                 WHERE r.role_code = ?
                """, rs -> {
            if (!rs.next()) throw new IllegalArgumentException("角色不存在");
            return new RoleScope(rs.getString("role_code"), rs.getString("scope_type"),
                    rs.getBoolean("privileged_sod"));
        }, roleCode);
    }

    @Transactional
    public boolean updateRoleScope(String roleCode, String scopeType) {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.ROLE_MANAGE);
        if (roleCode == null || roleCode.isBlank() || roleCode.length() > 64) {
            throw new IllegalArgumentException("角色编码无效");
        }
        if (!"ALL".equals(scopeType) && !"DEPARTMENT".equals(scopeType)
                && !"DEPARTMENT_TREE".equals(scopeType) && !"SELF".equals(scopeType)) {
            throw new IllegalArgumentException("不支持的数据范围类型");
        }
        long actorId = currentActorId();
        RoleScope current = jdbc.query("""
                SELECT r.role_code, r.privileged_sod, COALESCE(ds.scope_type, 'SELF') AS scope_type
                  FROM duno_role r
                  LEFT JOIN duno_role_data_scope ds ON ds.role_id = r.id
                 WHERE r.role_code = ?
                 FOR UPDATE OF r
                """, rs -> {
            if (!rs.next()) throw new IllegalArgumentException("角色不存在");
            return new RoleScope(rs.getString("role_code"), rs.getString("scope_type"),
                    rs.getBoolean("privileged_sod"));
        }, roleCode);
        if (current.privileged()) {
            throw new IdentityAccessDeniedException("三员分立角色的数据范围固定为全部数据，不能修改");
        }
        if (current.scopeType().equals(scopeType)) return false;
        jdbc.update("""
                INSERT INTO duno_role_data_scope (role_id, scope_type, updated_by, updated_at)
                SELECT id, ?, ?, CURRENT_TIMESTAMP FROM duno_role WHERE role_code = ?
                ON CONFLICT (role_id) DO UPDATE
                    SET scope_type = EXCLUDED.scope_type,
                        updated_by = EXCLUDED.updated_by,
                        updated_at = CURRENT_TIMESTAMP
                """, scopeType, actorId, roleCode);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, detail_json)
                VALUES ('ROLE_DATA_SCOPE_CHANGED', ?, jsonb_build_object(
                    'roleCode', ?, 'previousScope', ?, 'newScope', ?))
                """, actorId, roleCode, current.scopeType(), scopeType);
        return true;
    }

    private long currentActorId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication instanceof AnonymousAuthenticationToken
                || !authentication.isAuthenticated() || authentication.getName() == null
                || authentication.getName().isBlank() || "anonymousUser".equals(authentication.getName())) {
            throw new IdentityAccessDeniedException("需要有效的登录身份");
        }
        try {
            Long id = jdbc.queryForObject(
                    "SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                    Long.class, authentication.getName());
            if (id == null) throw new IdentityAccessDeniedException("当前账户不可用");
            return id;
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("当前账户不可用");
        }
    }

    public record UserScope(long actorId, Long departmentId, boolean all,
                            boolean department, boolean departmentTree) { }
    public record RoleScope(String roleCode, String scopeType, boolean privileged) { }
}
