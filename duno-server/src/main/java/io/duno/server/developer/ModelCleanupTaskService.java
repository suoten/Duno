package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * Non-destructive API for independently authorized cleanup preparation tasks.
 * This service deliberately has no execution or physical-deletion operation.
 */
@Service
public class ModelCleanupTaskService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public ModelCleanupTaskService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                   UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional
    public TaskView create(long modelId, long executionAuthorizationId, String note) {
        validateIds(modelId, executionAuthorizationId);
        requireNote(note);
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        ModelAccess model = lockModel(modelId);
        UserDataScopeService.UserScope scope = currentScope(model.createdBy());
        authorization.requireDataModelPermission(model.modelCode(), PermissionCodes.DataModel.Action.DELETE);

        Map<String, Object> auth;
        try {
            auth = jdbc.queryForMap("""
                    SELECT a.id, a.cleanup_batch_id, a.authorized_by, a.physical_deletion_enabled,
                           b.model_id, b.requester_department_id, b.requester_scope_all,
                           b.requester_scope_department, b.requester_scope_department_tree
                      FROM duno_data_model_cleanup_execution_authorization a
                      JOIN duno_data_model_cleanup_batch b ON b.id = a.cleanup_batch_id
                     WHERE a.id = ? AND b.model_id = ?
                    """, executionAuthorizationId, modelId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("清理执行授权不存在");
        }
        ModelRecordQueryService.requireSameCleanupScope(auth, scope);
        if (!Boolean.FALSE.equals(auth.get("physical_deletion_enabled"))) {
            throw new IllegalStateException("当前授权未保持物理删除关闭状态，拒绝创建准备任务");
        }
        if (scope.actorId() == ((Number) auth.get("authorized_by")).longValue()) {
            throw new IdentityAccessDeniedException("准备任务创建人必须区别于执行授权人");
        }
        Long taskId = jdbc.queryForObject("""
                INSERT INTO duno_data_model_cleanup_task
                    (cleanup_batch_id, execution_authorization_id, created_by, task_note)
                VALUES (?, ?, ?, ?)
                RETURNING id
                """, Long.class, ((Number) auth.get("cleanup_batch_id")).longValue(),
                executionAuthorizationId, scope.actorId(), note.trim());
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_CLEANUP_TASK_CREATED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'cleanupBatchId', ?, 'cleanupTaskId', ?,
                    'executionAuthorizationId', ?, 'physicalDeletionEnabled', FALSE))
                """, scope.actorId(), scope.actorId(), modelId,
                ((Number) auth.get("cleanup_batch_id")).longValue(), taskId, executionAuthorizationId);
        return loadTask(modelId, taskId, scope);
    }

    @Transactional
    public List<TaskSummary> list(long modelId) {
        if (modelId < 1) throw new IllegalArgumentException("数据模型 ID 无效");
        ModelAccess model = readModel(modelId);
        UserDataScopeService.UserScope scope = currentScope(model.createdBy());
        authorization.requireDataModelPermission(model.modelCode(), PermissionCodes.DataModel.Action.DELETE);
        List<TaskSummary> tasks = jdbc.query("""
                SELECT t.id, t.cleanup_batch_id, t.execution_authorization_id, t.created_by,
                       t.created_at, t.task_note,
                       (SELECT e.to_status FROM duno_data_model_cleanup_task_event e
                         WHERE e.cleanup_task_id = t.id
                         ORDER BY e.occurred_at DESC, e.id DESC LIMIT 1) AS current_status
                  FROM duno_data_model_cleanup_task t
                  JOIN duno_data_model_cleanup_execution_authorization a
                    ON a.id = t.execution_authorization_id
                  JOIN duno_data_model_cleanup_batch b ON b.id = t.cleanup_batch_id
                 WHERE b.model_id = ?
                   AND ((b.requester_scope_all = TRUE AND ? = TRUE)
                     OR (b.requester_scope_all = FALSE AND ? = FALSE
                         AND b.requester_department_id IS NOT DISTINCT FROM ?
                         AND b.requester_scope_department = ?
                         AND b.requester_scope_department_tree = ?))
                 ORDER BY t.created_at DESC, t.id DESC LIMIT 100
                """, (rs, rowNum) -> new TaskSummary(rs.getLong("id"), rs.getLong("cleanup_batch_id"),
                rs.getLong("execution_authorization_id"), rs.getLong("created_by"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getString("task_note"),
                rs.getString("current_status")), modelId, scope.all(), scope.all(),
                scope.departmentId(), scope.department(), scope.departmentTree());
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_CLEANUP_TASKS_LISTED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'modelCode', ?, 'resultCount', ?))
                """, scope.actorId(), scope.actorId(), modelId, model.modelCode(), tasks.size());
        return List.copyOf(tasks);
    }

    @Transactional
    public TaskView get(long modelId, long taskId) {
        validateIds(modelId, taskId);
        ModelAccess model = readModel(modelId);
        UserDataScopeService.UserScope scope = currentScope(model.createdBy());
        authorization.requireDataModelPermission(model.modelCode(), PermissionCodes.DataModel.Action.DELETE);
        return loadTask(modelId, taskId, scope);
    }

    @Transactional
    public TaskView appendEvent(long modelId, long taskId, String expectedFromStatus,
                                String toStatus, String note) {
        validateIds(modelId, taskId);
        requireNote(note);
        if (!isStatus(expectedFromStatus) || !isStatus(toStatus)) {
            throw new IllegalArgumentException("清理任务状态无效");
        }
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        ModelAccess model = lockModel(modelId);
        UserDataScopeService.UserScope scope = currentScope(model.createdBy());
        authorization.requireDataModelPermission(model.modelCode(), PermissionCodes.DataModel.Action.DELETE);

        Map<String, Object> task = lockTask(modelId, taskId);
        ModelRecordQueryService.requireSameCleanupScope(task, scope);
        String current = jdbc.queryForObject("""
                SELECT to_status FROM duno_data_model_cleanup_task_event
                 WHERE cleanup_task_id = ?
                 ORDER BY occurred_at DESC, id DESC LIMIT 1
                """, String.class, taskId);
        if (!current.equals(expectedFromStatus)) {
            throw new IllegalStateException("清理任务状态已变化，请刷新后重试");
        }
        if (!allowed(current, toStatus)) {
            throw new IllegalArgumentException("不允许的清理任务状态迁移: " + current + " -> " + toStatus);
        }
        Long authorizationActor = ((Number) task.get("authorized_by")).longValue();
        if (scope.actorId() == authorizationActor) {
            throw new IdentityAccessDeniedException("执行授权人不能操作清理准备任务");
        }
        jdbc.update("""
                INSERT INTO duno_data_model_cleanup_task_event
                    (cleanup_task_id, from_status, to_status, actor_user_id, event_note)
                VALUES (?, ?, ?, ?, ?)
                """, taskId, current, toStatus, scope.actorId(), note.trim());
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_CLEANUP_TASK_STATE_CHANGED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'cleanupTaskId', ?, 'fromStatus', ?, 'toStatus', ?,
                    'physicalDeletionEnabled', FALSE))
                """, scope.actorId(), scope.actorId(), modelId, taskId, current, toStatus);
        return loadTask(modelId, taskId, scope);
    }

    private TaskView loadTask(long modelId, long taskId, UserDataScopeService.UserScope scope) {
        Map<String, Object> row;
        try {
            row = jdbc.queryForMap("""
                    SELECT t.id, t.cleanup_batch_id, t.execution_authorization_id, t.created_by,
                           t.created_at, t.task_note, a.authorized_by,
                           b.requester_department_id, b.requester_scope_all,
                           b.requester_scope_department, b.requester_scope_department_tree,
                           (SELECT e.to_status FROM duno_data_model_cleanup_task_event e
                             WHERE e.cleanup_task_id = t.id
                             ORDER BY e.occurred_at DESC, e.id DESC LIMIT 1) AS current_status
                      FROM duno_data_model_cleanup_task t
                      JOIN duno_data_model_cleanup_execution_authorization a
                        ON a.id = t.execution_authorization_id
                      JOIN duno_data_model_cleanup_batch b ON b.id = t.cleanup_batch_id
                     WHERE b.model_id = ? AND t.id = ?
                    """, modelId, taskId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("清理准备任务不存在");
        }
        ModelRecordQueryService.requireSameCleanupScope(row, scope);
        List<TaskEvent> events = jdbc.query("""
                SELECT id, from_status, to_status, actor_user_id, occurred_at, event_note
                  FROM duno_data_model_cleanup_task_event
                 WHERE cleanup_task_id = ?
                 ORDER BY occurred_at ASC, id ASC
                """, (rs, rowNum) -> new TaskEvent(rs.getLong("id"), rs.getString("from_status"),
                rs.getString("to_status"), rs.getLong("actor_user_id"),
                rs.getObject("occurred_at", OffsetDateTime.class), rs.getString("event_note")), taskId);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_CLEANUP_TASK_DETAIL_VIEWED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'cleanupTaskId', ?, 'eventCount', ?))
                """, scope.actorId(), scope.actorId(), modelId, taskId, events.size());
        return new TaskView(((Number) row.get("id")).longValue(),
                ((Number) row.get("cleanup_batch_id")).longValue(),
                ((Number) row.get("execution_authorization_id")).longValue(),
                ((Number) row.get("created_by")).longValue(),
                ((Number) row.get("authorized_by")).longValue(),
                (OffsetDateTime) row.get("created_at"), (String) row.get("task_note"),
                (String) row.get("current_status"), false, events);
    }

    private Map<String, Object> lockTask(long modelId, long taskId) {
        try {
            return jdbc.queryForMap("""
                    SELECT t.id, t.cleanup_batch_id, t.execution_authorization_id,
                           a.authorized_by, b.requester_department_id, b.requester_scope_all,
                           b.requester_scope_department, b.requester_scope_department_tree
                      FROM duno_data_model_cleanup_task t
                      JOIN duno_data_model_cleanup_execution_authorization a
                        ON a.id = t.execution_authorization_id
                      JOIN duno_data_model_cleanup_batch b ON b.id = t.cleanup_batch_id
                     WHERE b.model_id = ? AND t.id = ?
                     FOR UPDATE OF t
                    """, modelId, taskId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("清理准备任务不存在");
        }
    }

    private ModelAccess lockModel(long modelId) {
        try {
            return jdbc.query("""
                    SELECT id, model_code, created_by FROM duno_data_model WHERE id = ? FOR UPDATE
                    """, rs -> {
                if (!rs.next()) throw new IllegalArgumentException("数据模型不存在");
                return new ModelAccess(rs.getLong("id"), rs.getString("model_code"),
                        rs.getLong("created_by"));
            }, modelId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("数据模型不存在");
        }
    }

    private ModelAccess readModel(long modelId) {
        try {
            return jdbc.query("""
                    SELECT id, model_code, created_by FROM duno_data_model WHERE id = ?
                    """, rs -> {
                if (!rs.next()) throw new IllegalArgumentException("数据模型不存在");
                return new ModelAccess(rs.getLong("id"), rs.getString("model_code"),
                        rs.getLong("created_by"));
            }, modelId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("数据模型不存在");
        }
    }

    private UserDataScopeService.UserScope currentScope(long modelCreator) {
        dataScopes.requireUserWithinCurrentScope(modelCreator);
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        if (scope == null) throw new IdentityAccessDeniedException("无法解析当前账户数据范围，已拒绝访问");
        return scope;
    }

    private static void validateIds(long modelId, long id) {
        if (modelId < 1 || id < 1) throw new IllegalArgumentException("数据模型或清理任务 ID 无效");
    }

    private static void requireNote(String note) {
        if (note == null || note.isBlank() || note.length() > 1000) {
            throw new IllegalArgumentException("说明不能为空且不能超过1000个字符");
        }
    }

    private static boolean isStatus(String status) {
        return status != null && List.of("CREATED", "PREPARING", "PREPARED", "BLOCKED", "CANCELLED")
                .contains(status);
    }

    static boolean allowed(String from, String to) {
        return ("CREATED".equals(from) && List.of("PREPARING", "BLOCKED", "CANCELLED").contains(to))
                || ("PREPARING".equals(from) && List.of("PREPARED", "BLOCKED", "CANCELLED").contains(to))
                || ("PREPARED".equals(from) && List.of("BLOCKED", "CANCELLED").contains(to));
    }

    private record ModelAccess(long id, String modelCode, long createdBy) { }

    public record TaskSummary(long id, long cleanupBatchId, long executionAuthorizationId,
                             long createdBy, OffsetDateTime createdAt, String note, String currentStatus) { }

    public record TaskEvent(long id, String fromStatus, String toStatus, long actorUserId,
                            OffsetDateTime occurredAt, String note) { }

    public record TaskView(long id, long cleanupBatchId, long executionAuthorizationId,
                           long createdBy, long authorizedBy, OffsetDateTime createdAt,
                           String note, String currentStatus, boolean physicalDeletionEnabled,
                           List<TaskEvent> events) {
        public TaskView { events = List.copyOf(events); }
    }
}
