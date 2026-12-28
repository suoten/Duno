package io.duno.server.audit;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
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

    public AuditEventQueryService(JdbcTemplate jdbc, PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    @Transactional(readOnly = true)
    public AuditPage search(String eventType, int page, int size) {
        authorization.requireCurrentUserPermission(PermissionCodes.Audit.EVENT_READ);
        if (page < 0) {
            throw new IllegalArgumentException("页码不能小于0");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("每页数量必须在1到100之间");
        }
        String normalizedType = eventType == null || eventType.isBlank() ? null : eventType.trim();
        if (normalizedType != null && normalizedType.length() > 80) {
            throw new IllegalArgumentException("事件类型长度不能超过80");
        }

        Long total = jdbc.queryForObject("""
                SELECT COUNT(*)
                  FROM duno_security_event
                 WHERE (? IS NULL OR event_type = ?)
                """, Long.class, normalizedType, normalizedType);
        List<AuditEvent> events = jdbc.query("""
                SELECT id, event_type, actor_user_id, subject_user_id,
                       detail_json::text AS detail_json, occurred_at
                  FROM duno_security_event
                 WHERE (? IS NULL OR event_type = ?)
                 ORDER BY occurred_at DESC, id DESC
                 LIMIT ? OFFSET ?
                """, (rs, rowNum) -> {
            Timestamp occurredAt = rs.getTimestamp("occurred_at");
            long actorId = rs.getLong("actor_user_id");
            Long actor = rs.wasNull() ? null : actorId;
            long subjectId = rs.getLong("subject_user_id");
            Long subject = rs.wasNull() ? null : subjectId;
            return new AuditEvent(rs.getLong("id"), rs.getString("event_type"),
                    actor, subject, rs.getString("detail_json"),
                    occurredAt == null ? null : occurredAt.toInstant());
        }, normalizedType, normalizedType, size, Math.multiplyExact((long) page, size));
        return new AuditPage(events, total == null ? 0 : total, page, size);
    }

    public record AuditEvent(long id, String eventType, Long actorUserId,
                             Long subjectUserId, String detailJson, Instant occurredAt) {
    }

    public record AuditPage(List<AuditEvent> items, long total, int page, int size) {
    }
}
