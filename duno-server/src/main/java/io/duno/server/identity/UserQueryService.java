package io.duno.server.identity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/**
 * Privacy-safe user directory. Authentication secrets and credential hashes are
 * deliberately excluded from this projection.
 */
@Service
public class UserQueryService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;

    public UserQueryService(JdbcTemplate jdbc, PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    @Transactional(readOnly = true)
    public List<UserSummary> listUsers() {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.USER_READ);
        return jdbc.query("""
                SELECT u.id, u.username, u.display_name, u.status, u.department_id,
                       d.department_name, u.last_login_at,
                       COALESCE((
                           SELECT string_agg(r.role_code, ',' ORDER BY r.role_code)
                             FROM duno_user_role ur
                             JOIN duno_role r ON r.id = ur.role_id
                            WHERE ur.user_id = u.id
                       ), '') AS role_codes,
                       COALESCE((
                           SELECT string_agg(p.position_code, ',' ORDER BY p.position_code)
                             FROM duno_user_position up
                             JOIN duno_position p ON p.id = up.position_id
                            WHERE up.user_id = u.id
                       ), '') AS position_codes
                  FROM duno_user u
                  LEFT JOIN duno_department d ON d.id = u.department_id
                 ORDER BY u.id ASC
                """, (rs, rowNum) -> {
            Timestamp lastLogin = rs.getTimestamp("last_login_at");
            return new UserSummary(rs.getLong("id"), rs.getString("username"),
                    rs.getString("display_name"), rs.getString("status"),
                    nullableLong(rs.getLong("department_id"), rs.wasNull()),
                    rs.getString("department_name"),
                    lastLogin == null ? null : lastLogin.toInstant(),
                    splitCodes(rs.getString("role_codes")),
                    splitCodes(rs.getString("position_codes")));
        });
    }

    private static Long nullableLong(long value, boolean wasNull) {
        return wasNull ? null : value;
    }

    private static List<String> splitCodes(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return List.of(value.split(","));
    }

    public record UserSummary(long id, String username, String displayName, String status,
                              Long departmentId, String departmentName, Instant lastLoginAt,
                              List<String> roleCodes, List<String> positionCodes) {
    }
}
