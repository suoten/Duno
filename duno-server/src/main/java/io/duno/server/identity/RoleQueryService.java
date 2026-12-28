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
                SELECT r.role_code, r.role_name, r.privileged_sod,
                       COUNT(rp.permission_id) AS permission_count
                  FROM duno_role r
                  LEFT JOIN duno_role_permission rp ON rp.role_id = r.id
                 GROUP BY r.id, r.role_code, r.role_name, r.privileged_sod
                 ORDER BY r.privileged_sod DESC, r.role_code ASC
                """, (rs, rowNum) -> new RoleSummary(
                rs.getString("role_code"),
                rs.getString("role_name"),
                rs.getBoolean("privileged_sod"),
                rs.getLong("permission_count")));
    }

    public record RoleSummary(String roleCode, String roleName,
                               boolean privileged, long permissionCount) {
    }
}
