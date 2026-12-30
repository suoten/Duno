package io.duno.server.identity;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;

/** Creates pending accounts with short-lived, single-use setup credentials. */
@Service
public class UserManagementService {
    private static final Duration SETUP_TOKEN_TTL = Duration.ofHours(24);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final PasswordEncoder passwordEncoder;
    private final UserDataScopeService dataScopes;

    public UserManagementService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                 PasswordEncoder passwordEncoder, UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.passwordEncoder = passwordEncoder;
        this.dataScopes = dataScopes;
    }

    @Transactional
    public CreatedUser create(String username, String displayName, Long departmentId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.USER_MANAGE);
        validate(username, 64, "用户名");
        validate(displayName, 128, "姓名");
        if (departmentId != null && departmentId < 1) throw new IllegalArgumentException("部门ID必须大于0");
        long actorId = actorId();
        dataScopes.requireDepartmentWithinCurrentScope(departmentId);
        if (departmentId != null) {
            Integer active = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM duno_department WHERE id = ? AND status = 'ACTIVE'",
                    Integer.class, departmentId);
            if (active == null || active != 1) throw new IllegalArgumentException("所属部门不存在或已停用");
        }

        String token = newSetupToken();
        String tokenHash = sha256(token);
        // password_hash is NOT NULL in the legacy schema. This random, undisclosed value
        // cannot be used by the new account and is replaced when the setup token is redeemed.
        String unusablePasswordHash = passwordEncoder.encode(newSetupToken());
        Long userId;
        try {
            userId = jdbc.queryForObject("""
                    INSERT INTO duno_user
                        (username, password_hash, display_name, department_id, status,
                         setup_token_hash, setup_token_expires_at)
                    VALUES (?, ?, ?, ?, 'PENDING', ?, CURRENT_TIMESTAMP + INTERVAL '24 hours')
                    RETURNING id
                    """, Long.class, username, unusablePasswordHash, displayName, departmentId, tokenHash);
        } catch (DuplicateKeyException duplicate) {
            throw new UsernameAlreadyExistsException();
        }
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('USER_CREATED', ?, ?, jsonb_build_object('username', ?, 'initialStatus', 'PENDING',
                    'setupTokenExpiresInHours', 24))
                """, actorId, userId, username);
        return new CreatedUser(userId, token, 24);
    }

    @Transactional
    public CreatedUser reissueSetupToken(long userId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.USER_MANAGE);
        if (userId < 1) throw new IllegalArgumentException("用户ID必须大于0");
        long actorId = actorId();
        dataScopes.requireUserWithinCurrentScope(userId);
        SetupAccount account;
        try {
            account = jdbc.queryForObject("""
                    SELECT id, status FROM duno_user WHERE id = ? FOR UPDATE
                    """, (rs, rowNum) -> new SetupAccount(rs.getLong("id"), rs.getString("status")), userId);
        } catch (EmptyResultDataAccessException missing) {
            throw new UserNotFoundException(userId);
        }
        if (!"PENDING".equals(account.status())) {
            throw new IllegalArgumentException("只有待启用账号可以重新签发初始化链接");
        }
        String token = newSetupToken();
        int changed = jdbc.update("""
                UPDATE duno_user
                   SET setup_token_hash = ?, setup_token_expires_at = CURRENT_TIMESTAMP + INTERVAL '24 hours',
                       setup_token_used_at = NULL, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND status = 'PENDING'
                """, sha256(token), userId);
        if (changed != 1) throw new IllegalStateException("初始化凭证签发失败");
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('USER_SETUP_TOKEN_REISSUED', ?, ?, jsonb_build_object('expiresInHours', 24))
                """, actorId, userId);
        return new CreatedUser(userId, token, 24);
    }

    @Transactional
    public void activate(String token, String newPassword) {
        if (token == null || token.length() < 32 || token.length() > 128) {
            throw new IllegalArgumentException("初始化链接无效或已过期");
        }
        if (newPassword == null || newPassword.length() < 12 || newPassword.length() > 128
                || !newPassword.equals(newPassword.trim())) {
            throw new IllegalArgumentException("密码长度必须为12到128位，且不能包含首尾空格");
        }
        String tokenHash = sha256(token);
        SetupAccount account;
        try {
            account = jdbc.queryForObject("""
                    SELECT id, status FROM duno_user
                     WHERE setup_token_hash = ?
                       AND setup_token_used_at IS NULL
                       AND setup_token_expires_at > CURRENT_TIMESTAMP
                     FOR UPDATE
                    """, (rs, rowNum) -> new SetupAccount(rs.getLong("id"), rs.getString("status")), tokenHash);
        } catch (EmptyResultDataAccessException invalid) {
            throw new IllegalArgumentException("初始化链接无效或已过期");
        }
        if (!"PENDING".equals(account.status())) {
            throw new IllegalArgumentException("初始化链接无效或已过期");
        }
        int changed = jdbc.update("""
                UPDATE duno_user
                   SET password_hash = ?, status = 'ACTIVE', setup_token_used_at = CURRENT_TIMESTAMP,
                       setup_token_hash = NULL, setup_token_expires_at = NULL,
                       failed_login_count = 0, locked_until = NULL,
                       policy_ver = policy_ver + 1, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND status = 'PENDING' AND setup_token_used_at IS NULL
                """, passwordEncoder.encode(newPassword), account.id());
        if (changed != 1) throw new IllegalArgumentException("初始化链接无效或已过期");
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, subject_user_id, detail_json)
                VALUES ('USER_ACTIVATED', ?, jsonb_build_object('activationMethod', 'ONE_TIME_SETUP_TOKEN'))
                """, account.id());
    }

    @Transactional
    public boolean updateProfile(long userId, String displayName) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.USER_MANAGE);
        if (userId < 1) throw new IllegalArgumentException("用户ID必须大于0");
        validate(displayName, 128, "姓名");
        long actorId = actorId();
        dataScopes.requireUserWithinCurrentScope(userId);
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

    private static String newSetupToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static void validate(String value, int max, String label) {
        if (value == null || value.isBlank() || value.length() > max || !value.equals(value.trim())) {
            throw new IllegalArgumentException(label + "不能为空、不能有首尾空格且长度不能超过" + max);
        }
    }

    public record CreatedUser(long userId, String setupToken, int expiresInHours) { }
    private record SetupAccount(long id, String status) { }
}
