package io.duno.server.identity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/** Privacy-safe, bounded user directory. Credential material is never selected. */
@Service
public class UserQueryService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public UserQueryService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                            UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional(readOnly = true)
    public UserPage searchUsers(String keyword, String status, Long departmentId, int page, int size) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.USER_READ);
        if (page < 0) {
            throw new IllegalArgumentException("页码不能小于0");
        }
        if (size < 1 || size > 100) {
            throw new IllegalArgumentException("每页数量必须在1到100之间");
        }
        if (departmentId != null && departmentId < 1) {
            throw new IllegalArgumentException("部门ID必须大于0");
        }
        String normalizedKeyword = keyword == null || keyword.isBlank() ? null : keyword.trim();
        String normalizedStatus = status == null || status.isBlank() ? null : status.trim();
        if (normalizedKeyword != null && normalizedKeyword.length() > 100) {
            throw new IllegalArgumentException("搜索关键词长度不能超过100");
        }
        if (normalizedStatus != null && normalizedStatus.length() > 20) {
            throw new IllegalArgumentException("用户状态长度不能超过20");
        }
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        String filter = """
                WHERE (CAST(? AS varchar) IS NULL OR u.username ILIKE '%' || ? || '%'
                       OR u.display_name ILIKE '%' || ? || '%')
                  AND (CAST(? AS varchar) IS NULL OR u.status = ?)
                  AND (CAST(? AS bigint) IS NULL OR u.department_id = ?)
                  AND (? = TRUE OR u.id = ?
                       OR (? = TRUE AND u.department_id = ?)
                       OR (? = TRUE AND u.department_id IN (SELECT id FROM actor_department_tree)))
                """;
        String scopedCte = """
                WITH RECURSIVE actor_department_tree(id) AS (
                    SELECT id FROM duno_department WHERE id = ?
                    UNION ALL
                    SELECT child.id FROM duno_department child
                    JOIN actor_department_tree parent ON child.parent_id = parent.id
                    WHERE child.status = 'ACTIVE'
                )
                """;
        Long total = jdbc.queryForObject(scopedCte + " SELECT COUNT(*) FROM duno_user u " + filter,
                Long.class, scope.departmentId(), normalizedKeyword, normalizedKeyword, normalizedKeyword,
                normalizedStatus, normalizedStatus, departmentId, departmentId,
                scope.all(), scope.actorId(), scope.department(), scope.departmentId(),
                scope.departmentTree());
        List<UserSummary> users = jdbc.query(scopedCte + """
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
                """ + filter + " ORDER BY u.id ASC LIMIT ? OFFSET ?", (rs, rowNum) -> {
            Timestamp lastLogin = rs.getTimestamp("last_login_at");
            return new UserSummary(rs.getLong("id"), rs.getString("username"),
                    rs.getString("display_name"), rs.getString("status"),
                    nullableLong(rs.getLong("department_id"), rs.wasNull()),
                    rs.getString("department_name"),
                    lastLogin == null ? null : lastLogin.toInstant(),
                    splitCodes(rs.getString("role_codes")),
                    splitCodes(rs.getString("position_codes")));
        }, scope.departmentId(), normalizedKeyword, normalizedKeyword, normalizedKeyword,
                normalizedStatus, normalizedStatus, departmentId, departmentId,
                scope.all(), scope.actorId(), scope.department(), scope.departmentId(),
                scope.departmentTree(), size, Math.multiplyExact((long) page, size));
        return new UserPage(users, total == null ? 0 : total, page, size);
    }

    @Transactional(readOnly = true)
    public UserSummary getUser(long userId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.USER_READ);
        if (userId < 1) {
            throw new IllegalArgumentException("用户ID必须大于0");
        }
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        List<UserSummary> users = jdbc.query("""
                WITH RECURSIVE actor_department_tree(id) AS (
                    SELECT id FROM duno_department WHERE id = ?
                    UNION ALL
                    SELECT child.id FROM duno_department child
                    JOIN actor_department_tree parent ON child.parent_id = parent.id
                    WHERE child.status = 'ACTIVE'
                )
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
                 WHERE u.id = ?
                   AND (? = TRUE OR u.id = ?
                        OR (? = TRUE AND u.department_id = ?)
                        OR (? = TRUE AND u.department_id IN (SELECT id FROM actor_department_tree)))
                """, (rs, rowNum) -> {
            Timestamp lastLogin = rs.getTimestamp("last_login_at");
            return new UserSummary(rs.getLong("id"), rs.getString("username"),
                    rs.getString("display_name"), rs.getString("status"),
                    nullableLong(rs.getLong("department_id"), rs.wasNull()),
                    rs.getString("department_name"),
                    lastLogin == null ? null : lastLogin.toInstant(),
                    splitCodes(rs.getString("role_codes")),
                    splitCodes(rs.getString("position_codes")));
        }, scope.departmentId(), userId, scope.all(), scope.actorId(),
                scope.department(), scope.departmentId(), scope.departmentTree());
        if (users.isEmpty()) {
            throw new UserNotFoundException(userId);
        }
        return users.get(0);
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

    public record UserPage(List<UserSummary> items, long total, int page, int size) {
    }
}
