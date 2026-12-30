package io.duno.server.identity;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Audited lifecycle transitions for user accounts; authentication locks remain security-owned. */
@Service
public class UserStatusManagementService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public UserStatusManagementService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                       UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional
    public boolean changeStatus(long userId, String newStatus) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.USER_MANAGE);
        if (userId < 1) {
            throw new IllegalArgumentException("用户ID必须大于0");
        }
        if (!"ACTIVE".equals(newStatus) && !"DISABLED".equals(newStatus)) {
            throw new IllegalArgumentException("用户状态只允许设置为 ACTIVE 或 DISABLED");
        }

        String actorName = currentActorName();
        Long actorId;
        try {
            actorId = jdbc.queryForObject(
                    "SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                    Long.class, actorName);
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("当前操作者账户不可用");
        }
        if (actorId == null) {
            throw new IdentityAccessDeniedException("当前操作者账户不可用");
        }

        dataScopes.requireUserWithinCurrentScope(userId);

        String currentStatus;
        try {
            currentStatus = jdbc.queryForObject(
                    "SELECT status FROM duno_user WHERE id = ? FOR UPDATE",
                    String.class, userId);
        } catch (EmptyResultDataAccessException missing) {
            throw new UserNotFoundException(userId);
        }
        if (currentStatus == null) {
            throw new UserNotFoundException(userId);
        }
        if ("LOCKED".equals(currentStatus)) {
            throw new IdentityAccessDeniedException("账户处于安全锁定状态，不能通过用户管理接口解除");
        }
        if (!"PENDING".equals(currentStatus) && !"ACTIVE".equals(currentStatus)
                && !"DISABLED".equals(currentStatus)) {
            throw new IllegalArgumentException("不支持的用户状态转换");
        }
        if (currentStatus.equals(newStatus)) {
            return false;
        }
        if (actorId == userId && "DISABLED".equals(newStatus)) {
            throw new IdentityAccessDeniedException("不能停用当前登录账户");
        }

        jdbc.update("""
                UPDATE duno_user
                   SET status = ?, policy_ver = policy_ver + 1, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ?
                """, newStatus, userId);
        jdbc.update("""
                INSERT INTO duno_security_event
                    (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('USER_STATUS_CHANGED', ?, ?, jsonb_build_object('from', ?, 'to', ?))
                """, actorId, userId, currentStatus, newStatus);
        return true;
    }

    private static String currentActorName() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication instanceof AnonymousAuthenticationToken
                || !authentication.isAuthenticated()
                || authentication.getName() == null || authentication.getName().isBlank()
                || "anonymousUser".equals(authentication.getName())) {
            throw new IdentityAccessDeniedException("需要有效的登录身份");
        }
        return authentication.getName();
    }
}
