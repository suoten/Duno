package io.duno.server.identity;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Manages grants on ordinary roles only. The actor is always resolved from the
 * authenticated server-side principal; callers cannot supply an actor identifier.
 * Grant/revoke and their audit event commit or roll back as one transaction.
 */
@Service
public class RolePermissionManagementService {
    private static final String GRANT_EVENT = "ROLE_PERMISSION_GRANTED";
    private static final String REVOKE_EVENT = "ROLE_PERMISSION_REVOKED";

    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;

    public RolePermissionManagementService(
            JdbcTemplate jdbc,
            PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    @Transactional
    public boolean grant(String roleCode, String permissionCode) {
        return changeGrant(roleCode, permissionCode, true);
    }

    @Transactional
    public boolean revoke(String roleCode, String permissionCode) {
        return changeGrant(roleCode, permissionCode, false);
    }

    private boolean changeGrant(String roleCode, String permissionCode, boolean grant) {
        requireCode(roleCode, "角色编码");
        requireCode(permissionCode, "权限编码");
        authorization.requireCurrentUserPermission(PermissionCodes.Security.PERMISSION_MANAGE);

        String actorName = currentActorName();
        Long actorId = jdbc.queryForObject(
                "SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                Long.class, actorName);
        if (actorId == null) {
            throw new IdentityAccessDeniedException("当前操作者账户不可用");
        }

        Long roleId = findRoleIdForUpdate(roleCode, grant);
        Long permissionId = findPermissionId(permissionCode);

        if (grant) {
            int changed = jdbc.update("""
                    INSERT INTO duno_role_permission (role_id, permission_id, granted_by)
                    VALUES (?, ?, ?)
                    ON CONFLICT (role_id, permission_id) DO NOTHING
                    """, roleId, permissionId, actorId);
            if (changed == 0) {
                return false;
            }
            recordEvent(GRANT_EVENT, actorId, roleCode, permissionCode);
            return true;
        }

        int changed = jdbc.update("""
                DELETE FROM duno_role_permission
                 WHERE role_id = ? AND permission_id = ?
                """, roleId, permissionId);
        if (changed == 0) {
            return false;
        }
        recordEvent(REVOKE_EVENT, actorId, roleCode, permissionCode);
        return true;
    }

    private Long findRoleIdForUpdate(String roleCode, boolean grant) {
        try {
            String roleLookup = grant ? """
                    SELECT id FROM duno_role
                     WHERE role_code = ? AND privileged_sod = FALSE AND status = 'ACTIVE'
                     FOR UPDATE
                    """ : """
                    SELECT id FROM duno_role
                     WHERE role_code = ? AND privileged_sod = FALSE
                     FOR UPDATE
                    """;
            Long roleId = jdbc.queryForObject(roleLookup, Long.class, roleCode);
            if (roleId == null) {
                throw new IdentityAccessDeniedException("不能通过普通角色授权服务修改三员角色");
            }
            return roleId;
        } catch (EmptyResultDataAccessException missingOrPrivileged) {
            throw new IdentityAccessDeniedException("角色不存在或属于受保护的三员角色");
        }
    }

    private Long findPermissionId(String permissionCode) {
        try {
            Long permissionId = jdbc.queryForObject(
                    "SELECT id FROM duno_permission WHERE permission_code = ?",
                    Long.class, permissionCode);
            if (permissionId == null) {
                throw new IllegalArgumentException("权限编码不存在");
            }
            return permissionId;
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("权限编码不存在");
        }
    }

    private void recordEvent(String eventType, long actorId, String roleCode, String permissionCode) {
        jdbc.update("""
                INSERT INTO duno_security_event
                    (event_type, actor_user_id, detail_json)
                VALUES (?, ?, jsonb_build_object('roleCode', ?, 'permissionCode', ?))
                """, eventType, actorId, roleCode, permissionCode);
    }

    private static String currentActorName() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication.getName() == null || authentication.getName().isBlank()
                || "anonymousUser".equals(authentication.getName())) {
            throw new IdentityAccessDeniedException("需要有效的登录身份");
        }
        return authentication.getName();
    }

    private static void requireCode(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + "不能为空");
        }
    }

}
