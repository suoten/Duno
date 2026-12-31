package io.duno.server.identity;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PositionManagementService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public PositionManagementService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                     UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional
    public long create(String code, String name, long departmentId, int sortOrder) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.POSITION_MANAGE);
        validateText(code, 64, "岗位编码");
        validateText(name, 128, "岗位名称");
        dataScopes.requireDepartmentWithinCurrentScope(departmentId);
        long actorId = actorId();
        requireActiveDepartment(departmentId);
        Long id = jdbc.queryForObject("""
                INSERT INTO duno_position (department_id, position_code, position_name, sort_order)
                VALUES (?, ?, ?, ?)
                RETURNING id
                """, Long.class, departmentId, code, name, sortOrder);
        audit(actorId, id, "POSITION_CREATED", code);
        return id;
    }

    @Transactional
    public boolean update(long positionId, String name, int sortOrder) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.POSITION_MANAGE);
        if (positionId < 1) throw new IllegalArgumentException("岗位ID必须大于0");
        validateText(name, 128, "岗位名称");
        lockPosition(positionId);
        dataScopes.requirePositionWithinCurrentScope(positionId);
        long actorId = actorId();
        jdbc.update("""
                UPDATE duno_position
                   SET position_name = ?, sort_order = ?, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ?
                """, name, sortOrder, positionId);
        audit(actorId, positionId, "POSITION_UPDATED", "updated");
        return true;
    }

    @Transactional
    public boolean disable(long positionId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.POSITION_MANAGE);
        if (positionId < 1) throw new IllegalArgumentException("岗位ID必须大于0");
        String status = lockPosition(positionId);
        dataScopes.requirePositionWithinCurrentScope(positionId);
        long actorId = actorId();
        if ("DISABLED".equals(status)) return false;
        Integer assigned = jdbc.queryForObject(
                "SELECT COUNT(*) FROM duno_user_position WHERE position_id = ?", Integer.class, positionId);
        if (assigned != null && assigned > 0) {
            throw new IdentityAccessDeniedException("岗位仍有在岗人员，不能停用");
        }
        jdbc.update("""
                UPDATE duno_position SET status = 'DISABLED', updated_at = CURRENT_TIMESTAMP WHERE id = ?
                """, positionId);
        audit(actorId, positionId, "POSITION_DISABLED", "disabled");
        return true;
    }

    private void requireActiveDepartment(long departmentId) {
        if (departmentId < 1) throw new IllegalArgumentException("部门ID必须大于0");
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM duno_department WHERE id = ? AND status = 'ACTIVE'
                """, Integer.class, departmentId);
        if (count == null || count != 1) throw new IllegalArgumentException("所属部门不存在或已停用");
    }

    private String lockPosition(long id) {
        try {
            return jdbc.queryForObject("SELECT status FROM duno_position WHERE id = ? FOR UPDATE",
                    String.class, id);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("岗位不存在");
        }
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

    private void audit(long actorId, long subjectId, String event, String value) {
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES (?, ?, ?, jsonb_build_object('value', ?))
                """, event, actorId, subjectId, value);
    }

    private static void validateText(String value, int max, String label) {
        if (value == null || value.isBlank() || value.length() > max || !value.equals(value.trim())) {
            throw new IllegalArgumentException(label + "不能为空、不能有首尾空格且长度不能超过" + max);
        }
    }
}
