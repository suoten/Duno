package io.duno.server.identity;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Audited department transfers for user accounts. */
@Service
public class UserDepartmentAssignmentService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public UserDepartmentAssignmentService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                           UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional
    public boolean assign(long userId, long departmentId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.USER_MANAGE);
        if (userId < 1 || departmentId < 1) {
            throw new IllegalArgumentException("用户ID和部门ID必须大于0");
        }
        long actorId = actorId();
        dataScopes.requireUserWithinCurrentScope(userId);
        dataScopes.requireDepartmentWithinCurrentScope(departmentId);

        Long currentDepartmentId;
        try {
            currentDepartmentId = jdbc.queryForObject(
                    "SELECT department_id FROM duno_user WHERE id = ? FOR UPDATE", Long.class, userId);
        } catch (EmptyResultDataAccessException missing) {
            throw new UserNotFoundException(userId);
        }
        if (currentDepartmentId != null && currentDepartmentId == departmentId) return false;
        Integer assignedPositions = jdbc.queryForObject(
                "SELECT COUNT(*) FROM duno_user_position WHERE user_id = ?", Integer.class, userId);
        if (assignedPositions != null && assignedPositions > 0) {
            throw new IdentityAccessDeniedException("用户仍有岗位任职，请先撤销现有岗位后再调整部门");
        }
        try {
            String departmentStatus = jdbc.queryForObject(
                    "SELECT status FROM duno_department WHERE id = ? FOR UPDATE", String.class, departmentId);
            if (!"ACTIVE".equals(departmentStatus)) {
                throw new IllegalArgumentException("目标部门不存在或已停用");
            }
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("目标部门不存在或已停用");
        }
        jdbc.update("""
                UPDATE duno_user
                   SET department_id = ?, policy_ver = policy_ver + 1, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ?
                """, departmentId, userId);
        jdbc.update("""
                INSERT INTO duno_security_event
                    (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('USER_DEPARTMENT_CHANGED', ?, ?, jsonb_build_object('fromDepartmentId', ?, 'toDepartmentId', ?))
                """, actorId, userId, currentDepartmentId, departmentId);
        return true;
    }

    private long actorId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated()
                || auth.getName() == null || auth.getName().isBlank() || "anonymousUser".equals(auth.getName())) {
            throw new IdentityAccessDeniedException("需要有效的登录身份");
        }
        try {
            Long id = jdbc.queryForObject(
                    "SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'", Long.class, auth.getName());
            if (id == null) throw new IdentityAccessDeniedException("当前操作者账户不可用");
            return id;
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("当前操作者账户不可用");
        }
    }
}
