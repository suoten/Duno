package io.duno.server.identity;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Explicit, audited recovery for temporary login throttling; never reactivates disabled accounts. */
@Service
public class UserLoginLockRecoveryService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public UserLoginLockRecoveryService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                        UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional
    public boolean unlock(long userId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.USER_UNLOCK);
        if (userId < 1) throw new IllegalArgumentException("用户ID必须大于0");
        long actorId = actorId();
        dataScopes.requireUserWithinCurrentScope(userId);
        Account account;
        try {
            account = jdbc.queryForObject("""
                    SELECT status, failed_login_count, locked_until
                      FROM duno_user WHERE id = ? FOR UPDATE
                    """, (rs, rowNum) -> new Account(rs.getString("status"),
                    rs.getInt("failed_login_count"), rs.getTimestamp("locked_until") != null), userId);
        } catch (EmptyResultDataAccessException missing) {
            throw new UserNotFoundException(userId);
        }
        if (!"ACTIVE".equals(account.status())) {
            throw new IdentityAccessDeniedException("仅允许解除有效账号的登录临时锁定；不会自动启用停用或待启用账号");
        }
        if (account.failedLoginCount() == 0 && !account.locked()) return false;
        jdbc.update("""
                UPDATE duno_user
                   SET failed_login_count = 0, locked_until = NULL,
                       policy_ver = policy_ver + 1, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ?
                """, userId);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('USER_LOGIN_LOCK_RELEASED', ?, ?, jsonb_build_object('previousFailedLoginCount', ?))
                """, actorId, userId, account.failedLoginCount());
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

    private record Account(String status, int failedLoginCount, boolean locked) { }
}
