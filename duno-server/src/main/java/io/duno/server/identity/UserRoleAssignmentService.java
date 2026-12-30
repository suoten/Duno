package io.duno.server.identity;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Assigns ordinary roles only; privileged SOD roles use the dedicated workflow. */
@Service
public class UserRoleAssignmentService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public UserRoleAssignmentService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                     UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional
    public boolean assign(long userId, String roleCode) {
        return change(userId, roleCode, true);
    }

    @Transactional
    public boolean revoke(long userId, String roleCode) {
        return change(userId, roleCode, false);
    }

    private boolean change(long userId, String roleCode, boolean assign) {
        if (userId < 1) {
            throw new IllegalArgumentException("用户ID必须大于0");
        }
        if (roleCode == null || roleCode.isBlank() || roleCode.length() > 64) {
            throw new IllegalArgumentException("角色编码无效");
        }
        authorization.requireCurrentUserPermission(PermissionCodes.Security.ROLE_MANAGE);
        long actorId = resolveActorId();

        dataScopes.requireUserWithinCurrentScope(userId);

        String targetStatus;
        try {
            targetStatus = jdbc.queryForObject(
                    "SELECT status FROM duno_user WHERE id = ? FOR UPDATE", String.class, userId);
        } catch (EmptyResultDataAccessException missing) {
            throw new UserNotFoundException(userId);
        }
        if (!"ACTIVE".equals(targetStatus) && !"DISABLED".equals(targetStatus)
                && !"PENDING".equals(targetStatus)) {
            throw new IdentityAccessDeniedException("不能为安全锁定或无效状态的账户分配角色");
        }

        Long roleId;
        try {
            String roleLookup = assign ? """
                    SELECT id FROM duno_role
                     WHERE role_code = ? AND privileged_sod = FALSE AND status = 'ACTIVE'
                     FOR UPDATE
                    """ : """
                    SELECT id FROM duno_role
                     WHERE role_code = ? AND privileged_sod = FALSE
                     FOR UPDATE
                    """;
            roleId = jdbc.queryForObject(roleLookup, Long.class, roleCode);
        } catch (EmptyResultDataAccessException missingOrPrivileged) {
            throw new IdentityAccessDeniedException("角色不存在或属于受保护的三员角色");
        }
        if (roleId == null) {
            throw new IdentityAccessDeniedException("角色不存在或属于受保护的三员角色");
        }

        if (assign) {
            int changed = jdbc.update("""
                    INSERT INTO duno_user_role (user_id, role_id, assigned_by)
                    VALUES (?, ?, ?)
                    ON CONFLICT (user_id, role_id) DO NOTHING
                    """, userId, roleId, actorId);
            if (changed == 0) {
                return false;
            }
            recordEvent("USER_ROLE_ASSIGNED", actorId, userId, roleCode);
            return true;
        }

        int changed = jdbc.update("""
                DELETE FROM duno_user_role
                 WHERE user_id = ? AND role_id = ?
                """, userId, roleId);
        if (changed == 0) {
            return false;
        }
        recordEvent("USER_ROLE_REVOKED", actorId, userId, roleCode);
        return true;
    }

    private long resolveActorId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication instanceof AnonymousAuthenticationToken
                || !authentication.isAuthenticated()
                || authentication.getName() == null || authentication.getName().isBlank()
                || "anonymousUser".equals(authentication.getName())) {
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

    private void recordEvent(String eventType, long actorId, long subjectId, String roleCode) {
        jdbc.update("""
                INSERT INTO duno_security_event
                    (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES (?, ?, ?, jsonb_build_object('roleCode', ?))
                """, eventType, actorId, subjectId, roleCode);
    }
}
