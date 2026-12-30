package io.duno.server.identity;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Assigns active, department-scoped positions to users with transactional audit. */
@Service
public class UserPositionAssignmentService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public UserPositionAssignmentService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                         UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional
    public boolean assign(long userId, String positionCode) {
        return change(userId, positionCode, true);
    }

    @Transactional
    public boolean revoke(long userId, String positionCode) {
        return change(userId, positionCode, false);
    }

    private boolean change(long userId, String positionCode, boolean assign) {
        if (userId < 1) {
            throw new IllegalArgumentException("用户ID必须大于0");
        }
        if (positionCode == null || positionCode.isBlank() || positionCode.length() > 64) {
            throw new IllegalArgumentException("岗位编码无效");
        }
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.USER_MANAGE);
        long actorId = resolveActorId();

        dataScopes.requireUserWithinCurrentScope(userId);

        UserTarget user;
        try {
            user = jdbc.queryForObject("""
                    SELECT id, department_id, status
                      FROM duno_user
                     WHERE id = ?
                     FOR UPDATE
                    """, (rs, rowNum) -> new UserTarget(
                    rs.getLong("id"), rs.getLong("department_id"), rs.getString("status")), userId);
        } catch (EmptyResultDataAccessException missing) {
            throw new UserNotFoundException(userId);
        }
        if (user == null || !("ACTIVE".equals(user.status()) || "DISABLED".equals(user.status())
                || "PENDING".equals(user.status()))) {
            throw new IdentityAccessDeniedException("不能为安全锁定或无效状态的账户分配岗位");
        }

        PositionTarget position;
        try {
            position = jdbc.queryForObject("""
                    SELECT id, department_id, status
                      FROM duno_position
                     WHERE position_code = ?
                     FOR UPDATE
                    """, (rs, rowNum) -> new PositionTarget(
                    rs.getLong("id"), rs.getLong("department_id"), rs.getString("status")), positionCode);
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("岗位不存在");
        }
        if (position == null || !"ACTIVE".equals(position.status())) {
            throw new IdentityAccessDeniedException("岗位不存在或已停用");
        }
        if (position.departmentId() != user.departmentId()) {
            throw new IdentityAccessDeniedException("只能分配所属部门的岗位");
        }

        if (assign) {
            int changed = jdbc.update("""
                    INSERT INTO duno_user_position (user_id, position_id, assigned_by)
                    VALUES (?, ?, ?)
                    ON CONFLICT (user_id, position_id) DO NOTHING
                    """, userId, position.id(), actorId);
            if (changed == 0) {
                return false;
            }
            recordEvent("USER_POSITION_ASSIGNED", actorId, userId, positionCode);
            return true;
        }

        int changed = jdbc.update("""
                DELETE FROM duno_user_position
                 WHERE user_id = ? AND position_id = ?
                """, userId, position.id());
        if (changed == 0) {
            return false;
        }
        recordEvent("USER_POSITION_REVOKED", actorId, userId, positionCode);
        return true;
    }

    private long resolveActorId() {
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
            if (id == null) {
                throw new IdentityAccessDeniedException("当前操作者账户不可用");
            }
            return id;
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("当前操作者账户不可用");
        }
    }

    private void recordEvent(String eventType, long actorId, long subjectId, String positionCode) {
        jdbc.update("""
                INSERT INTO duno_security_event
                    (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES (?, ?, ?, jsonb_build_object('positionCode', ?))
                """, eventType, actorId, subjectId, positionCode);
    }

    record UserTarget(long id, long departmentId, String status) {
    }

    record PositionTarget(long id, long departmentId, String status) {
    }
}
