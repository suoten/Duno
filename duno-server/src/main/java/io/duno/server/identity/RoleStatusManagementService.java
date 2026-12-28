package io.duno.server.identity;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/** Enables or disables ordinary roles; privileged SOD roles are immutable in lifecycle. */
@Service
public class RoleStatusManagementService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;

    public RoleStatusManagementService(JdbcTemplate jdbc, PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    @Transactional
    public boolean changeStatus(String roleCode, String status) {
        if (roleCode == null || roleCode.isBlank() || roleCode.length() > 64) {
            throw new IllegalArgumentException("角色编码无效");
        }
        if (!"ACTIVE".equals(status) && !"DISABLED".equals(status)) {
            throw new IllegalArgumentException("角色状态只能是 ACTIVE 或 DISABLED");
        }
        authorization.requireCurrentUserPermission(PermissionCodes.Security.ROLE_MANAGE);
        long actorId = actorId();

        Map<String, Object> role;
        try {
            role = jdbc.queryForMap("""
                    SELECT id, status, privileged_sod
                      FROM duno_role
                     WHERE role_code = ?
                     FOR UPDATE
                    """, roleCode);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("角色不存在");
        }
        long roleId = ((Number) role.get("id")).longValue();
        String previousStatus = (String) role.get("status");
        boolean privileged = Boolean.TRUE.equals(role.get("privileged_sod"));
        if (privileged) {
            throw new IdentityAccessDeniedException("三员分立角色不能停用或修改状态");
        }
        if (status.equals(previousStatus)) {
            return false;
        }

        int changed = jdbc.update("""
                UPDATE duno_role
                   SET status = ?
                 WHERE id = ? AND privileged_sod = FALSE
                """, status, roleId);
        if (changed != 1) {
            throw new IllegalStateException("角色状态更新失败");
        }
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, detail_json)
                VALUES (?, ?, jsonb_build_object('roleCode', ?, 'previousStatus', ?, 'newStatus', ?))
                """, "DISABLED".equals(status) ? "ROLE_DISABLED" : "ROLE_ENABLED",
                actorId, roleCode, previousStatus, status);
        return true;
    }

    private long actorId() {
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
            if (id == null) throw new IdentityAccessDeniedException("当前操作者账户不可用");
            return id;
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("当前操作者账户不可用");
        }
    }
}
