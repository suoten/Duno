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

    public PositionQueryService(JdbcTemplate jdbc, PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    @Transactional(readOnly = true)
    public List<PositionSummary> listPositions() {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.POSITION_READ);
        return jdbc.query("""
                SELECT p.id, p.department_id, d.department_name,
                       p.position_code, p.position_name, p.sort_order, p.status,
                       COUNT(up.user_id) AS user_count
                  FROM duno_position p
                  JOIN duno_department d ON d.id = p.department_id
                  LEFT JOIN duno_user_position up ON up.position_id = p.id
                 GROUP BY p.id, p.department_id, d.department_name,
                          p.position_code, p.position_name, p.sort_order, p.status
                 ORDER BY d.sort_order ASC, d.department_code ASC,
                          p.sort_order ASC, p.position_code ASC
                """, (rs, rowNum) -> new PositionSummary(
                rs.getLong("id"), rs.getLong("department_id"),
                rs.getString("department_name"), rs.getString("position_code"),
                rs.getString("position_name"), rs.getInt("sort_order"),
                rs.getString("status"), rs.getLong("user_count")));
    }

    public record PositionSummary(long id, long departmentId, String departmentName,
                                  String positionCode, String positionName,
                                  int sortOrder, String status, long userCount) {
    }
}
