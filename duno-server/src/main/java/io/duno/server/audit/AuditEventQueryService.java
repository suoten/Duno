package io.duno.server.audit;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/** Read-only, bounded audit search. Sensitive event details are exposed only to audit readers. */
@Service
public class AuditEventQueryService {
    private static final int MAX_PAGE_SIZE = 100;
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public AuditEventQueryService(JdbcTemplate jdbc, PermissionAuthorizationService authorization, UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional(readOnly = true)
    public AuditPage search(String eventType, String actorUsername, String subjectUsername,
                            Instant from, Instant to, int page, int size) {
        authorization.requireCurrentUserPermission(PermissionCodes.Audit.EVENT_READ);
        if (page < 0) throw new IllegalArgumentException("页码不能小于0");
        if (size < 1 || size > MAX_PAGE_SIZE) throw new IllegalArgumentException("每页数量必须在1到100之间");
        String normalizedType = normalize(eventType);
        String normalizedActor = normalize(actorUsername);
        String normalizedSubject = normalize(subjectUsername);
        if (normalizedType != null && normalizedType.length() > 80) throw new IllegalArgumentException("事件类型长度不能超过80");
        if (normalizedActor != null && normalizedActor.length() > 64) throw new IllegalArgumentException("操作者用户名长度不能超过64");
        if (normalizedSubject != null && normalizedSubject.length() > 64) throw new IllegalArgumentException("关联用户用户名长度不能超过64");
        if (from != null && to != null && to.isBefore(from)) {
            throw new IllegalArgumentException("结束时间不能早于开始时间");
        }
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        Timestamp fromTimestamp = from == null ? null : Timestamp.from(from);
        Timestamp toTimestamp = to == null ? null : Timestamp.from(to);

        Long total = jdbc.queryForObject("""
                WITH RECURSIVE actor_department_tree(id) AS (SELECT id FROM duno_department WHERE id = ? UNION SELECT child.id FROM duno_department child JOIN actor_department_tree parent ON child.parent_id = parent.id WHERE child.status = 'ACTIVE') SELECT COUNT(*)
                  FROM duno_security_event e
                  LEFT JOIN duno_user actor ON actor.id = e.actor_user_id
                  LEFT JOIN duno_user subject ON subject.id = e.subject_user_id
                 WHERE (? IS NULL OR e.event_type = ?)
                   AND (? IS NULL OR LOWER(actor.username) = LOWER(?))
                   AND (? IS NULL OR LOWER(subject.username) = LOWER(?))
                   AND (CAST(? AS timestamptz) IS NULL OR e.occurred_at >= CAST(? AS timestamptz))
                   AND (CAST(? AS timestamptz) IS NULL OR e.occurred_at <= CAST(? AS timestamptz))
                   AND (? = TRUE OR (e.actor_user_id IS NOT NULL AND (e.actor_user_id = ? OR (? = TRUE AND actor.department_id = ?) OR (? = TRUE AND actor.department_id IN (SELECT id FROM actor_department_tree))) AND (e.subject_user_id IS NULL OR subject.id = ? OR (? = TRUE AND subject.department_id = ?) OR (? = TRUE AND subject.department_id IN (SELECT id FROM actor_department_tree)))))
                """, Long.class, scope.departmentId(), normalizedType, normalizedType, normalizedActor, normalizedActor, normalizedSubject, normalizedSubject, fromTimestamp, fromTimestamp, toTimestamp, toTimestamp, scope.all(), scope.actorId(), scope.department(), scope.departmentId(), scope.departmentTree(), scope.actorId(), scope.department(), scope.departmentId(), scope.departmentTree());
        List<AuditEvent> events = jdbc.query("""
                WITH RECURSIVE actor_department_tree(id) AS (SELECT id FROM duno_department WHERE id = ? UNION SELECT child.id FROM duno_department child JOIN actor_department_tree parent ON child.parent_id = parent.id WHERE child.status = 'ACTIVE') SELECT e.id, e.event_type, e.actor_user_id, e.subject_user_id,
                       actor.username AS actor_username, actor.display_name AS actor_display_name,
                       subject.username AS subject_username, subject.display_name AS subject_display_name,
                       e.detail_json::text AS detail_json, e.occurred_at
                  FROM duno_security_event e
                  LEFT JOIN duno_user actor ON actor.id = e.actor_user_id
                  LEFT JOIN duno_user subject ON subject.id = e.subject_user_id
                 WHERE (? IS NULL OR e.event_type = ?)
                   AND (? IS NULL OR LOWER(actor.username) = LOWER(?))
                   AND (? IS NULL OR LOWER(subject.username) = LOWER(?))
                   AND (CAST(? AS timestamptz) IS NULL OR e.occurred_at >= CAST(? AS timestamptz))
                   AND (CAST(? AS timestamptz) IS NULL OR e.occurred_at <= CAST(? AS timestamptz))
                   AND (? = TRUE OR (e.actor_user_id IS NOT NULL AND (e.actor_user_id = ? OR (? = TRUE AND actor.department_id = ?) OR (? = TRUE AND actor.department_id IN (SELECT id FROM actor_department_tree))) AND (e.subject_user_id IS NULL OR subject.id = ? OR (? = TRUE AND subject.department_id = ?) OR (? = TRUE AND subject.department_id IN (SELECT id FROM actor_department_tree)))))
                 ORDER BY e.occurred_at DESC, e.id DESC
                 LIMIT ? OFFSET ?
                """, (rs, rowNum) -> {
            Timestamp occurredAt = rs.getTimestamp("occurred_at");
            long actorId = rs.getLong("actor_user_id");
            Long actor = rs.wasNull() ? null : actorId;
            long subjectId = rs.getLong("subject_user_id");
            Long subject = rs.wasNull() ? null : subjectId;
            return new AuditEvent(rs.getLong("id"), rs.getString("event_type"),
                    actor, rs.getString("actor_username"), rs.getString("actor_display_name"),
                    subject, rs.getString("subject_username"), rs.getString("subject_display_name"),
                    rs.getString("detail_json"), occurredAt == null ? null : occurredAt.toInstant());
        }, scope.departmentId(), normalizedType, normalizedType, normalizedActor, normalizedActor, normalizedSubject, normalizedSubject, fromTimestamp, fromTimestamp, toTimestamp, toTimestamp, scope.all(), scope.actorId(), scope.department(), scope.departmentId(), scope.departmentTree(), scope.actorId(), scope.department(), scope.departmentId(), scope.departmentTree(), size, Math.multiplyExact((long) page, size));
        return new AuditPage(events, total == null ? 0 : total, page, size);
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public record AuditEvent(long id, String eventType, Long actorUserId,
                             String actorUsername, String actorDisplayName,
                             Long subjectUserId, String subjectUsername, String subjectDisplayName,
                             String detailJson, Instant occurredAt) { }
    public record AuditPage(List<AuditEvent> items, long total, int page, int size) { }
}
