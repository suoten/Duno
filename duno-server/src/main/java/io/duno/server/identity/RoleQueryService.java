package io.duno.server.identity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** Read-only role catalog for authenticated administrators. */
@Service
public class RoleQueryService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;

    public RoleQueryService(JdbcTemplate jdbc, PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    @Transactional(readOnly = true)
    public List<RoleSummary> listRoles() {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.ROLE_READ);
        return jdbc.query("""
                SELECT r.role_code, r.role_name, r.privileged_sod, r.status,
                       COUNT(rp.permission_id) AS permission_count
                  FROM duno_role r
                  LEFT JOIN duno_role_permission rp ON rp.role_id = r.id
                 GROUP BY r.id, r.role_code, r.role_name, r.privileged_sod, r.status
                 ORDER BY r.privileged_sod DESC, r.role_code ASC
                """, (rs, rowNum) -> new RoleSummary(
                rs.getString("role_code"),
                rs.getString("role_name"),
                rs.getBoolean("privileged_sod"),
                rs.getString("status"),
                rs.getLong("permission_count")));
    }

    @Transactional(readOnly = true)
    public RoleDetail getRole(String roleCode) {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.ROLE_READ);
        if (roleCode == null || roleCode.isBlank()) {
            throw new IllegalArgumentException("角色编码不能为空");
        }
        List<PermissionSummary> permissions = jdbc.query("""
                SELECT p.permission_code, p.permission_name, p.resource_code,
                       p.action_code, p.description
                  FROM duno_role r
                  JOIN duno_role_permission rp ON rp.role_id = r.id
                  JOIN duno_permission p ON p.id = rp.permission_id
                 WHERE r.role_code = ?
                 ORDER BY p.resource_code, p.action_code, p.permission_code
                """, (rs, rowNum) -> new PermissionSummary(
                rs.getString("permission_code"), rs.getString("permission_name"),
                rs.getString("resource_code"), rs.getString("action_code"),
                rs.getString("description")), roleCode);
        List<RoleSummary> roles = jdbc.query("""
                SELECT role_code, role_name, privileged_sod, status,
                       (SELECT COUNT(*) FROM duno_role_permission rp WHERE rp.role_id = duno_role.id) AS permission_count
                  FROM duno_role WHERE role_code = ?
                """, (rs, rowNum) -> new RoleSummary(rs.getString("role_code"),
                rs.getString("role_name"), rs.getBoolean("privileged_sod"),
                rs.getString("status"), rs.getLong("permission_count")), roleCode);
        if (roles.isEmpty()) {
            throw new IllegalArgumentException("角色不存在");
        }
        return new RoleDetail(roles.get(0), permissions);
    }

    @Transactional(readOnly = true)
    public List<PermissionSummary> listPermissions() {
        authorization.requireCurrentUserPermission(PermissionCodes.Security.ROLE_READ);
        return jdbc.query("""
                SELECT permission_code, permission_name, resource_code,
                       action_code, description
                  FROM duno_permission
                 ORDER BY resource_code, action_code, permission_code
                """, (rs, rowNum) -> new PermissionSummary(
                rs.getString("permission_code"), rs.getString("permission_name"),
                rs.getString("resource_code"), rs.getString("action_code"),
                rs.getString("description")));
    }

    public record PermissionSummary(String permissionCode, String permissionName,
                                    String resourceCode, String actionCode, String description) {
    }

    public record RoleDetail(RoleSummary role, List<PermissionSummary> permissions) {
    }

    public record RoleSummary(String roleCode, String roleName,
                               boolean privileged, String status, long permissionCount) {
    }
}
