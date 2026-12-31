package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@Service
public class BackupOperationalAlertService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public BackupOperationalAlertService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
            UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    /** Opens an alert or refreshes the existing active event without duplicating it. */
    @Transactional
    public Alert observe(String eventType, String severity, String summary) {
        validate(eventType, severity, summary);
        return jdbc.queryForObject("""
            INSERT INTO duno_backup_operational_alert
                (event_type, severity, status, summary, first_seen_at, last_seen_at, occurrence_count)
            VALUES (?, ?, 'OPEN', ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 1)
            ON CONFLICT (event_type) WHERE status IN ('OPEN', 'ACKNOWLEDGED')
            DO UPDATE SET severity = EXCLUDED.severity,
                          summary = EXCLUDED.summary,
                          last_seen_at = CURRENT_TIMESTAMP,
                          occurrence_count = duno_backup_operational_alert.occurrence_count + 1
            RETURNING id, event_type, severity, status, summary, first_seen_at, last_seen_at,
                      acknowledged_at, acknowledged_by, acknowledgement_note,
                      resolved_at, resolved_by, resolution_reason, occurrence_count,
                      assignee_user_id, assigned_at, assignment_note,
                      sla_escalation_count, last_sla_escalated_at
            """, this::mapAlert, eventType, severity, summary);
    }

    /** Automatic recovery closes both unacknowledged and acknowledged alerts. */
    @Transactional
    public void resolve(String eventType) {
        if (eventType == null || eventType.isBlank()) throw new IllegalArgumentException("eventType 不能为空");
        jdbc.update("""
            UPDATE duno_backup_operational_alert
               SET status = 'RESOLVED', resolved_at = CURRENT_TIMESTAMP,
                   resolved_by = NULL, resolution_reason = '自动巡检确认问题已恢复'
             WHERE event_type = ? AND status IN ('OPEN', 'ACKNOWLEDGED')
            """, eventType);
    }

    @Transactional
    public Alert acknowledge(long alertId, String note) {
        requireAllScope();
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (alertId < 1) throw new IllegalArgumentException("告警 ID 无效");
        String reason = normalizeNote(note, "确认说明");
        long actor = actorId();
        Alert current = lockAlert(alertId);
        if (!"OPEN".equals(current.status())) {
            throw new IllegalStateException("只有 OPEN 状态的告警可以确认");
        }
        Alert saved = jdbc.queryForObject("""
            UPDATE duno_backup_operational_alert
               SET status = 'ACKNOWLEDGED', acknowledged_at = CURRENT_TIMESTAMP,
                   acknowledged_by = ?, acknowledgement_note = ?
             WHERE id = ? AND status = 'OPEN'
            RETURNING id, event_type, severity, status, summary, first_seen_at, last_seen_at,
                      acknowledged_at, acknowledged_by, acknowledgement_note,
                      resolved_at, resolved_by, resolution_reason, occurrence_count,
                      assignee_user_id, assigned_at, assignment_note,
                      sla_escalation_count, last_sla_escalated_at
            """, this::mapAlert, actor, reason, alertId);
        recordAction(alertId, actor, "ACKNOWLEDGED", reason, null, current.assigneeUserId());
        return saved;
    }

    @Transactional
    public Alert resolveManually(long alertId, String reason) {
        requireAllScope();
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (alertId < 1) throw new IllegalArgumentException("告警 ID 无效");
        String note = normalizeNote(reason, "关闭原因");
        long actor = actorId();
        Alert current = lockAlert(alertId);
        if (!"OPEN".equals(current.status()) && !"ACKNOWLEDGED".equals(current.status())) {
            throw new IllegalStateException("只有未关闭的告警可以手动关闭");
        }
        Alert saved = jdbc.queryForObject("""
            UPDATE duno_backup_operational_alert
               SET status = 'RESOLVED', resolved_at = CURRENT_TIMESTAMP,
                   resolved_by = ?, resolution_reason = ?
             WHERE id = ? AND status IN ('OPEN', 'ACKNOWLEDGED')
            RETURNING id, event_type, severity, status, summary, first_seen_at, last_seen_at,
                      acknowledged_at, acknowledged_by, acknowledgement_note,
                      resolved_at, resolved_by, resolution_reason, occurrence_count,
                      assignee_user_id, assigned_at, assignment_note,
                      sla_escalation_count, last_sla_escalated_at
            """, this::mapAlert, actor, note, alertId);
        recordAction(alertId, actor, "RESOLVED", note, null, current.assigneeUserId());
        return saved;
    }

    @Transactional
    public Alert assign(long alertId, long targetUserId, String note) {
        requireAllScope();
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (alertId < 1 || targetUserId < 1) throw new IllegalArgumentException("告警或负责人 ID 无效");
        String reason = normalizeNote(note, "分派说明");
        long actor = actorId();
        Alert current = lockAlert(alertId);
        if ("RESOLVED".equals(current.status())) throw new IllegalStateException("已关闭告警不能分派");
        try {
            jdbc.queryForObject("""
                SELECT id FROM duno_user WHERE id = ? AND status = 'ACTIVE'
                """, Long.class, targetUserId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("负责人不存在或账户未启用");
        }
        String action = current.assigneeUserId() == null ? "ASSIGNED" : "REASSIGNED";
        Alert saved = jdbc.queryForObject("""
            UPDATE duno_backup_operational_alert
               SET assignee_user_id = ?, assigned_at = CURRENT_TIMESTAMP, assignment_note = ?
             WHERE id = ? AND status IN ('OPEN', 'ACKNOWLEDGED')
            RETURNING id, event_type, severity, status, summary, first_seen_at, last_seen_at,
                      acknowledged_at, acknowledged_by, acknowledgement_note,
                      resolved_at, resolved_by, resolution_reason, occurrence_count,
                      assignee_user_id, assigned_at, assignment_note,
                      sla_escalation_count, last_sla_escalated_at
            """, this::mapAlert, targetUserId, reason, alertId);
        recordAction(alertId, actor, action, reason, targetUserId, targetUserId);
        String notificationType = "ASSIGNED".equals(action)
                ? "BACKUP_ALERT_ASSIGNED" : "BACKUP_ALERT_REASSIGNED";
        String notificationNote = reason.length() > 300 ? reason.substring(0, 300) + "…" : reason;
        jdbc.update("""
            INSERT INTO duno_user_notification
                (user_id, notification_type, title, message, related_alert_id, dedupe_key)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (dedupe_key) DO NOTHING
            """, targetUserId, notificationType,
            "收到备份运维告警",
            "告警 " + saved.eventType() + " 已" + ("ASSIGNED".equals(action) ? "分派" : "转交")
                    + "给你。处理说明：" + notificationNote + "。告警摘要：" + saved.summary(),
            alertId, "backup-alert-assignment-" + alertId + "-" + saved.assignedAt().toEpochMilli());
        return saved;
    }

    @Transactional(readOnly = true)
    public List<Alert> history(int limit) {
        requireAllScope();
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        return jdbc.query("""
            SELECT id, event_type, severity, status, summary, first_seen_at, last_seen_at,
                   acknowledged_at, acknowledged_by, acknowledgement_note,
                   resolved_at, resolved_by, resolution_reason, occurrence_count,
                   assignee_user_id, assigned_at, assignment_note,
                      sla_escalation_count, last_sla_escalated_at
              FROM duno_backup_operational_alert
             ORDER BY last_seen_at DESC, id DESC LIMIT ?
            """, this::mapAlert, limit);
    }

    @Transactional(readOnly = true)
    public List<AlertAssigneeCandidate> searchAssignees(String keyword, int limit) {
        requireAllScope();
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("limit 必须在1到50之间");
        String query = keyword == null || keyword.isBlank() ? null : keyword.trim();
        if (query != null && query.length() > 100) throw new IllegalArgumentException("搜索关键词不能超过100个字符");
        return jdbc.query("""
            SELECT id, username, display_name
              FROM duno_user
             WHERE status = 'ACTIVE'
               AND (CAST(? AS varchar) IS NULL OR username ILIKE '%' || ? || '%'
                    OR display_name ILIKE '%' || ? || '%')
             ORDER BY display_name, username, id
             LIMIT ?
            """, (rs, row) -> new AlertAssigneeCandidate(rs.getLong("id"),
                rs.getString("username"), rs.getString("display_name")),
            query, query, query, limit);
    }

    @Transactional(readOnly = true)
    public List<Alert> assignedToCurrentUser(int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        long currentUserId = actorId();
        return jdbc.query("""
            SELECT id, event_type, severity, status, summary, first_seen_at, last_seen_at,
                   acknowledged_at, acknowledged_by, acknowledgement_note,
                   resolved_at, resolved_by, resolution_reason, occurrence_count,
                   assignee_user_id, assigned_at, assignment_note,
                   sla_escalation_count, last_sla_escalated_at
              FROM duno_backup_operational_alert
             WHERE assignee_user_id = ?
             ORDER BY CASE WHEN status = 'RESOLVED' THEN 1 ELSE 0 END,
                      CASE severity WHEN 'CRITICAL' THEN 0 WHEN 'WARNING' THEN 1 ELSE 2 END,
                      last_seen_at DESC, id DESC
             LIMIT ?
            """, this::mapAlert, currentUserId, limit);
    }

    @Transactional(readOnly = true)
    public NotificationInbox notifications(int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit 必须在1到100之间");
        long userId = actorId();
        long unread = jdbc.queryForObject("""
            SELECT COUNT(*) FROM duno_user_notification WHERE user_id = ? AND read_at IS NULL
            """, Long.class, userId);
        List<AlertNotification> items = jdbc.query("""
            SELECT id, notification_type, title, message, related_alert_id, created_at, read_at
              FROM duno_user_notification
             WHERE user_id = ?
             ORDER BY created_at DESC, id DESC
             LIMIT ?
            """, (rs, row) -> new AlertNotification(rs.getLong("id"), rs.getString("notification_type"),
                rs.getString("title"), rs.getString("message"), nullableLong(rs, "related_alert_id"),
                instant(rs.getTimestamp("created_at")), instant(rs.getTimestamp("read_at"))), userId, limit);
        return new NotificationInbox(unread, items);
    }

    @Transactional
    public boolean markNotificationRead(long notificationId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (notificationId < 1) throw new IllegalArgumentException("通知 ID 无效");
        int changed = jdbc.update("""
            UPDATE duno_user_notification
               SET read_at = CURRENT_TIMESTAMP
             WHERE id = ? AND user_id = ? AND read_at IS NULL
            """, notificationId, actorId());
        return changed == 1;
    }

    @Transactional
    public int markAllNotificationsRead() {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        return jdbc.update("""
            UPDATE duno_user_notification
               SET read_at = CURRENT_TIMESTAMP
             WHERE user_id = ? AND read_at IS NULL
            """, actorId());
    }

    @Transactional(readOnly = true)
    public AlertMetrics metrics() {
        requireAllScope();
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        return jdbc.queryForObject("""
            SELECT COUNT(*) FILTER (WHERE status = 'OPEN') AS open_count,
                   COUNT(*) FILTER (WHERE status = 'ACKNOWLEDGED') AS acknowledged_count,
                   COUNT(*) FILTER (WHERE severity = 'CRITICAL' AND status <> 'RESOLVED') AS critical_count,
                   COUNT(*) FILTER (WHERE first_seen_at >= CURRENT_TIMESTAMP - INTERVAL '30 days') AS events_30d,
                   AVG(EXTRACT(EPOCH FROM (acknowledged_at - first_seen_at)) * 1000)
                       FILTER (WHERE acknowledged_at IS NOT NULL
                           AND first_seen_at >= CURRENT_TIMESTAMP - INTERVAL '30 days') AS average_acknowledgement_ms,
                   AVG(EXTRACT(EPOCH FROM (resolved_at - first_seen_at)) * 1000)
                       FILTER (WHERE resolved_at IS NOT NULL
                           AND first_seen_at >= CURRENT_TIMESTAMP - INTERVAL '30 days') AS average_resolution_ms
              FROM duno_backup_operational_alert
            """, (rs, row) -> new AlertMetrics(
                rs.getLong("open_count"), rs.getLong("acknowledged_count"),
                rs.getLong("critical_count"), rs.getLong("events_30d"),
                nullableDouble(rs, "average_acknowledgement_ms"),
                nullableDouble(rs, "average_resolution_ms")));
    }

    @Transactional(readOnly = true)
    public List<AlertAction> actions(long alertId, int limit) {
        requireAllScope();
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (alertId < 1) throw new IllegalArgumentException("告警 ID 无效");
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        return jdbc.query("""
            SELECT id, alert_id, actor_user_id, action, note, created_at, target_user_id
              FROM duno_backup_operational_alert_action
             WHERE alert_id = ?
             ORDER BY id DESC LIMIT ?
            """, (rs, row) -> new AlertAction(rs.getLong("id"), rs.getLong("alert_id"),
                rs.getLong("actor_user_id"), rs.getString("action"), rs.getString("note"),
                rs.getTimestamp("created_at").toInstant(), nullableLong(rs, "target_user_id")), alertId, limit);
    }

    private void requireAllScope() {
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        if (scope == null || !scope.all()) {
            throw new IdentityAccessDeniedException("全平台备份运维告警仅允许 ALL 数据范围账户访问");
        }
    }

    private Alert lockAlert(long alertId) {
        try {
            return jdbc.queryForObject("""
                SELECT id, event_type, severity, status, summary, first_seen_at, last_seen_at,
                       acknowledged_at, acknowledged_by, acknowledgement_note,
                       resolved_at, resolved_by, resolution_reason, occurrence_count,
                       assignee_user_id, assigned_at, assignment_note,
                      sla_escalation_count, last_sla_escalated_at
                  FROM duno_backup_operational_alert WHERE id = ? FOR UPDATE
                """, this::mapAlert, alertId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("告警记录不存在");
        }
    }

    private void recordAction(long alertId, long actor, String action, String note,
            Long targetUserId, Long assigneeUserId) {
        jdbc.update("""
            INSERT INTO duno_backup_operational_alert_action
                (alert_id, actor_user_id, action, note, target_user_id, assignee_user_id)
            VALUES (?, ?, ?, ?, ?, ?)
            """, alertId, actor, action, note, targetUserId, assigneeUserId);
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

    private Alert mapAlert(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new Alert(rs.getLong("id"), rs.getString("event_type"), rs.getString("severity"),
                rs.getString("status"), rs.getString("summary"),
                instant(rs.getTimestamp("first_seen_at")), instant(rs.getTimestamp("last_seen_at")),
                instant(rs.getTimestamp("acknowledged_at")), nullableLong(rs, "acknowledged_by"),
                rs.getString("acknowledgement_note"), instant(rs.getTimestamp("resolved_at")),
                nullableLong(rs, "resolved_by"), rs.getString("resolution_reason"),
                rs.getLong("occurrence_count"), nullableLong(rs, "assignee_user_id"),
                instant(rs.getTimestamp("assigned_at")), rs.getString("assignment_note"),
                rs.getInt("sla_escalation_count"), instant(rs.getTimestamp("last_sla_escalated_at")));
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static Long nullableLong(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static Double nullableDouble(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        Object value = rs.getObject(column);
        return value == null ? null : ((Number) value).doubleValue();
    }

    private static String normalizeNote(String value, String field) {
        String note = value == null ? "" : value.trim();
        if (note.isEmpty() || note.length() > 500) {
            throw new IllegalArgumentException(field + "长度必须在1到500之间");
        }
        return note;
    }

    private void validate(String eventType, String severity, String summary) {
        if (eventType == null || !eventType.matches("[A-Z][A-Z0-9_]{1,63}"))
            throw new IllegalArgumentException("eventType 格式无效");
        if (!List.of("INFO", "WARNING", "CRITICAL").contains(severity))
            throw new IllegalArgumentException("severity 无效");
        if (summary == null || summary.isBlank() || summary.length() > 500)
            throw new IllegalArgumentException("summary 长度必须在1到500之间");
    }

    public record Alert(long id, String eventType, String severity, String status, String summary,
            Instant firstSeenAt, Instant lastSeenAt, Instant acknowledgedAt, Long acknowledgedBy,
            String acknowledgementNote, Instant resolvedAt, Long resolvedBy, String resolutionReason,
            long occurrenceCount, Long assigneeUserId, Instant assignedAt, String assignmentNote,
            int slaEscalationCount, Instant lastSlaEscalatedAt) { }

    public record AlertAction(long id, long alertId, long actorUserId, String action,
            String note, Instant createdAt, Long targetUserId) { }

    public record AlertAssigneeCandidate(long id, String username, String displayName) { }

    public record AlertNotification(long id, String notificationType, String title, String message,
            Long relatedAlertId, Instant createdAt, Instant readAt) { }

    public record NotificationInbox(long unreadCount, List<AlertNotification> notifications) { }

    public record AlertMetrics(long openCount, long acknowledgedCount, long criticalCount,
            long eventsLast30Days, Double averageAcknowledgementMs, Double averageResolutionMs) { }
}
