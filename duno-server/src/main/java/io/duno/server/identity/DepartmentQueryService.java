package io.duno.server.identity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** Read-only organization directory for authorized administrators. */
@Service
public class DepartmentQueryService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public DepartmentQueryService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                  UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional(readOnly = true)
    public List<DepartmentSummary> listDepartments() {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.DEPARTMENT_READ);
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        return jdbc.query("""
                WITH RECURSIVE actor_department_tree(id) AS (
                    SELECT id FROM duno_department WHERE id = ?
                    UNION
                    SELECT child.id FROM duno_department child
                    JOIN actor_department_tree parent ON child.parent_id = parent.id
                    WHERE child.status = 'ACTIVE'
                )
                SELECT d.id, d.parent_id, parent.department_name AS parent_name,
                       d.department_code, d.department_name, d.sort_order, d.status,
                       COUNT(u.id) AS user_count
                  FROM duno_department d
                  LEFT JOIN duno_department parent ON parent.id = d.parent_id
                  LEFT JOIN duno_user u ON u.department_id = d.id
                       AND (? = TRUE OR u.id = ?
                            OR (? = TRUE AND u.department_id = ?)
                            OR (? = TRUE AND u.department_id IN (SELECT id FROM actor_department_tree)))
                 WHERE (? = TRUE OR d.id = ?
                        OR (? = TRUE AND d.id = ?)
                        OR (? = TRUE AND d.id IN (SELECT id FROM actor_department_tree)))
                 GROUP BY d.id, d.parent_id, parent.department_name,
                          d.department_code, d.department_name, d.sort_order, d.status
                 ORDER BY d.sort_order ASC, d.department_code ASC
                """, (rs, rowNum) -> {
            long parentId = rs.getLong("parent_id");
            Long parent = rs.wasNull() ? null : parentId;
            return new DepartmentSummary(rs.getLong("id"), parent,
                    rs.getString("parent_name"), rs.getString("department_code"),
                    rs.getString("department_name"), rs.getInt("sort_order"),
                    rs.getString("status"), rs.getLong("user_count"));
        }, scope.departmentId(), scope.all(), scope.actorId(), scope.department(),
                scope.departmentId(), scope.departmentTree(), scope.all(), scope.departmentId(),
                scope.department(), scope.departmentId(), scope.departmentTree());
    }

    public record DepartmentSummary(long id, Long parentId, String parentName,
                                    String departmentCode, String departmentName,
                                    int sortOrder, String status, long userCount) {
    }
}
