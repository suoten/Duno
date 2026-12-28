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

    public DepartmentQueryService(JdbcTemplate jdbc, PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    @Transactional(readOnly = true)
    public List<DepartmentSummary> listDepartments() {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.DEPARTMENT_READ);
        return jdbc.query("""
                SELECT d.id, d.parent_id, parent.department_name AS parent_name,
                       d.department_code, d.department_name, d.sort_order, d.status,
                       COUNT(u.id) AS user_count
                  FROM duno_department d
                  LEFT JOIN duno_department parent ON parent.id = d.parent_id
                  LEFT JOIN duno_user u ON u.department_id = d.id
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
        });
    }

    public record DepartmentSummary(long id, Long parentId, String parentName,
                                    String departmentCode, String departmentName,
                                    int sortOrder, String status, long userCount) {
    }
}
