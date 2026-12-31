package io.duno.server.identity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** Read-only position directory with department and assignment counts. */
@Service
public class PositionQueryService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public PositionQueryService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional(readOnly = true)
    public List<PositionSummary> listPositions() {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.POSITION_READ);
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        return jdbc.query("""
                WITH RECURSIVE actor_department_tree(id) AS (
                    SELECT id FROM duno_department WHERE id = ?
                    UNION
                    SELECT child.id FROM duno_department child
                    JOIN actor_department_tree parent ON child.parent_id = parent.id
                    WHERE child.status = 'ACTIVE'
                )
                SELECT p.id, p.department_id, d.department_name,
                       p.position_code, p.position_name, p.sort_order, p.status,
                       COUNT(DISTINCT visible_user.id) AS user_count
                  FROM duno_position p
                  JOIN duno_department d ON d.id = p.department_id
                  LEFT JOIN duno_user_position up ON up.position_id = p.id
                  LEFT JOIN duno_user visible_user ON visible_user.id = up.user_id
                       AND (? = TRUE OR visible_user.id = ?
                            OR (? = TRUE AND visible_user.department_id = ?)
                            OR (? = TRUE AND visible_user.department_id IN (SELECT id FROM actor_department_tree)))
                 WHERE (? = TRUE OR d.id = ?
                        OR (? = TRUE AND d.id = ?)
                        OR (? = TRUE AND d.id IN (SELECT id FROM actor_department_tree)))
                 GROUP BY p.id, p.department_id, d.department_name,
                          p.position_code, p.position_name, p.sort_order, p.status
                 ORDER BY d.sort_order ASC, d.department_code ASC,
                          p.sort_order ASC, p.position_code ASC
                """, (rs, rowNum) -> new PositionSummary(
                rs.getLong("id"), rs.getLong("department_id"),
                rs.getString("department_name"), rs.getString("position_code"),
                rs.getString("position_name"), rs.getInt("sort_order"),
                rs.getString("status"), rs.getLong("user_count")),
                scope.departmentId(), scope.all(), scope.actorId(), scope.department(),
                scope.departmentId(), scope.departmentTree(), scope.all(), scope.departmentId(),
                scope.department(), scope.departmentId(), scope.departmentTree());
    }

    public record PositionSummary(long id, long departmentId, String departmentName,
                                  String positionCode, String positionName,
                                  int sortOrder, String status, long userCount) {
    }
}
