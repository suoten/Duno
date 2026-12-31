package io.duno.server.identity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Performs database-backed permission checks for the currently authenticated principal.
 * The caller cannot supply an actor id or username, preventing identity substitution
 * at service boundaries. No permission result is cached: changes take effect immediately.
 */
@Service
public class PermissionAuthorizationService {
    private final JdbcTemplate jdbc;

    public PermissionAuthorizationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Checks the exact model-scoped CRUD grant registered by migration V99.
     * Model identifiers and actions are allow-listed before any database lookup.
     */
    @Transactional(readOnly = true)
    public void requireDataModelPermission(String modelCode, PermissionCodes.DataModel.Action action) {
        requireCurrentUserPermission(PermissionCodes.DataModel.permissionCode(modelCode, action));
    }

    @Transactional(readOnly = true)
    public boolean hasCurrentUserPermission(String permissionCode) {
        if (permissionCode == null || permissionCode.isBlank()) {
            throw new IllegalArgumentException("权限编码不能为空");
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            return false;
        }
        Integer granted = jdbc.queryForObject("""
                SELECT COUNT(*)
                  FROM duno_user u
                  JOIN duno_user_role ur ON ur.user_id = u.id
                  JOIN duno_role r ON r.id = ur.role_id
                  JOIN duno_role_permission rp ON rp.role_id = r.id
                  JOIN duno_permission p ON p.id = rp.permission_id
                 WHERE u.username = ?
                   AND u.status = 'ACTIVE'
                   AND r.status = 'ACTIVE'
                   AND p.permission_code = ?
                """, Integer.class, authentication.getName(), permissionCode);
        return granted != null && granted > 0;
    }

    @Transactional(readOnly = true)
    public void requireCurrentUserPermission(String permissionCode) {
        if (permissionCode == null || permissionCode.isBlank()) {
            throw new IllegalArgumentException("权限编码不能为空");
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            throw new IdentityAccessDeniedException("需要有效的登录身份");
        }

        Integer granted = jdbc.queryForObject("""
                SELECT COUNT(*)
                  FROM duno_user u
                  JOIN duno_user_role ur ON ur.user_id = u.id
                  JOIN duno_role r ON r.id = ur.role_id
                  JOIN duno_role_permission rp ON rp.role_id = r.id
                  JOIN duno_permission p ON p.id = rp.permission_id
                 WHERE u.username = ?
                   AND u.status = 'ACTIVE'
                   AND r.status = 'ACTIVE'
                   AND p.permission_code = ?
                """, Integer.class, authentication.getName(), permissionCode);

        if (granted == null || granted < 1) {
            throw new IdentityAccessDeniedException("当前账户没有执行此操作的权限");
        }
    }
}
