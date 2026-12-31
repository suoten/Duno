package io.duno.server.identity;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DepartmentManagementService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public DepartmentManagementService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                       UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional
    public long create(String code, String name, Long parentId, int sortOrder) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.DEPARTMENT_MANAGE);
        validateText(code, 64, "部门编码");
        validateText(name, 128, "部门名称");
        if (parentId == null) dataScopes.requireRootDepartmentManagement();
        else dataScopes.requireDepartmentWithinCurrentScope(parentId);
        long actorId = actorId();
        validateParent(parentId, null);
        Long id = jdbc.queryForObject("""
                INSERT INTO duno_department
                    (department_code, department_name, parent_id, sort_order)
                VALUES (?, ?, ?, ?)
                RETURNING id
                """, Long.class, code, name, parentId, sortOrder);
        audit(actorId, id, "DEPARTMENT_CREATED", "created");
        return id;
    }

    @Transactional
    public boolean update(long departmentId, String name, Long parentId, int sortOrder) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.DEPARTMENT_MANAGE);
        if (departmentId < 1) throw new IllegalArgumentException("部门ID必须大于0");
        validateText(name, 128, "部门名称");
        lockDepartment(departmentId);
        dataScopes.requireDepartmentWithinCurrentScope(departmentId);
        if (parentId == null) dataScopes.requireRootDepartmentManagement();
        else dataScopes.requireDepartmentWithinCurrentScope(parentId);
        long actorId = actorId();
        validateParent(parentId, departmentId);
        int changed = jdbc.update("""
                UPDATE duno_department
                   SET department_name = ?, parent_id = ?, sort_order = ?, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ?
                """, name, parentId, sortOrder, departmentId);
        if (changed == 0) throw new IllegalArgumentException("部门不存在");
        audit(actorId, departmentId, "DEPARTMENT_UPDATED", "updated");
        return true;
    }

    @Transactional
    public boolean disable(long departmentId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Identity.DEPARTMENT_MANAGE);
        if (departmentId < 1) throw new IllegalArgumentException("部门ID必须大于0");
        String status = lockDepartment(departmentId);
        dataScopes.requireDepartmentWithinCurrentScope(departmentId);
        long actorId = actorId();
        if ("DISABLED".equals(status)) return false;
        Integer users = jdbc.queryForObject(
                "SELECT COUNT(*) FROM duno_user WHERE department_id = ?", Integer.class, departmentId);
        Integer children = jdbc.queryForObject("""
                SELECT COUNT(*) FROM duno_department WHERE parent_id = ? AND status = 'ACTIVE'
                """, Integer.class, departmentId);
        if ((users != null && users > 0) || (children != null && children > 0)) {
            throw new IdentityAccessDeniedException("部门仍有关联用户或启用中的下级部门，不能停用");
        }
        jdbc.update("UPDATE duno_department SET status = 'DISABLED', updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                departmentId);
        audit(actorId, departmentId, "DEPARTMENT_DISABLED", "disabled");
        return true;
    }

    private void validateParent(Long parentId, Long selfId) {
        if (parentId == null) return;
        if (parentId < 1 || (selfId != null && parentId.equals(selfId))) {
            throw new IllegalArgumentException("上级部门无效");
        }
        Integer active = jdbc.queryForObject("""
                SELECT COUNT(*) FROM duno_department WHERE id = ? AND status = 'ACTIVE'
                """, Integer.class, parentId);
        if (active == null || active != 1) throw new IllegalArgumentException("上级部门不存在或已停用");
        if (selfId != null) {
            Integer cycle = jdbc.queryForObject("""
                    WITH RECURSIVE descendants(id) AS (
                        SELECT id FROM duno_department WHERE parent_id = ?
                        UNION ALL
                        SELECT d.id FROM duno_department d JOIN descendants x ON d.parent_id = x.id
                    )
                    SELECT COUNT(*) FROM descendants WHERE id = ?
                    """, Integer.class, selfId, parentId);
            if (cycle != null && cycle > 0) throw new IllegalArgumentException("不能将部门移动到自己的下级部门");
        }
    }

    private String lockDepartment(long id) {
        try {
            return jdbc.queryForObject("SELECT status FROM duno_department WHERE id = ? FOR UPDATE",
                    String.class, id);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("部门不存在");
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

    private void audit(long actorId, long subjectId, String event, String action) {
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES (?, ?, ?, jsonb_build_object('action', ?))
                """, event, actorId, subjectId, action);
    }

    private static void validateText(String value, int max, String label) {
        if (value == null || value.isBlank() || value.length() > max || !value.equals(value.trim())) {
            throw new IllegalArgumentException(label + "不能为空、不能有首尾空格且长度不能超过" + max);
        }
    }
}
