package io.duno.server.identity;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Creates pending accounts and maintains their non-credential profile fields. */
@Service
public class UserManagementService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final PasswordEncoder passwordEncoder;

    public UserManagementService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                 PasswordEncoder passwordEncoder) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.passwordEncoder = passwordEncoder;
    }

    @Transactional
    public long create(String username, String displayName, String initialPassword, Long departmentId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.USER_MANAGE);
        validate(username, 64, "用户名");
        validate(displayName, 128, "姓名");
        if (initialPassword == null || initialPassword.length() < 12 || initialPassword.length() > 128
                || !initialPassword.equals(initialPassword.trim())) {
            throw new IllegalArgumentException("初始密码长度必须为12到128位，且不能包含首尾空格");
        }
        if (departmentId != null && departmentId < 1) throw new IllegalArgumentException("部门ID必须大于0");
        long actorId = actorId();
        if (departmentId != null) {
            Integer active = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM duno_department WHERE id = ? AND status = 'ACTIVE'",
                    Integer.class, departmentId);
            if (active == null || active != 1) throw new IllegalArgumentException("所属部门不存在或已停用");
        }
        String passwordHash = passwordEncoder.encode(initialPassword);
        Long userId = jdbc.queryForObject("""
                INSERT INTO duno_user (username, password_hash, display_name, department_id, status)
                VALUES (?, ?, ?, ?, 'PENDING')
                RETURNING id
                """, Long.class, username, passwordHash, displayName, departmentId);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('USER_CREATED', ?, ?, jsonb_build_object('username', ?, 'initialStatus', 'PENDING'))
                """, actorId, userId, username);
        return userId;
    }

    @Transactional
    public boolean updateProfile(long userId, String displayName) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.USER_MANAGE);
        if (userId < 1) throw new IllegalArgumentException("用户ID必须大于0");
        validate(displayName, 128, "姓名");
        long actorId = actorId();
        try {
            jdbc.queryForObject("SELECT id FROM duno_user WHERE id = ? FOR UPDATE", Long.class, userId);
        } catch (EmptyResultDataAccessException missing) {
            throw new UserNotFoundException(userId);
        }
        int changed = jdbc.update("""
                UPDATE duno_user SET display_name = ?, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND display_name <> ?
                """, displayName, userId, displayName);
        if (changed == 0) return false;
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('USER_PROFILE_UPDATED', ?, ?, jsonb_build_object('fields', jsonb_build_array('displayName')))
                """, actorId, userId);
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

    private static void validate(String value, int max, String label) {
        if (value == null || value.isBlank() || value.length() > max || !value.equals(value.trim())) {
            throw new IllegalArgumentException(label + "不能为空、不能有首尾空格且长度不能超过" + max);
        }
    }
}
