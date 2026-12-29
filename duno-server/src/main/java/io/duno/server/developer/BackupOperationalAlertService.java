package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Service
public class BackupOperationalAlertService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;

    public BackupOperationalAlertService(JdbcTemplate jdbc, PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    /** Opens an alert or refreshes the existing open event without duplicating it. */
    @Transactional
    public Alert observe(String eventType, String severity, String summary) {
        validate(eventType, severity, summary);
        return jdbc.queryForObject("""
            INSERT INTO duno_backup_operational_alert
                (event_type, severity, status, summary, first_seen_at, last_seen_at, occurrence_count)
            VALUES (?, ?, 'OPEN', ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 1)
            ON CONFLICT (event_type) WHERE status = 'OPEN'
            DO UPDATE SET severity = EXCLUDED.severity,
                          summary = EXCLUDED.summary,
                          last_seen_at = CURRENT_TIMESTAMP,
                          occurrence_count = duno_backup_operational_alert.occurrence_count + 1
            RETURNING id, event_type, severity, status, summary, first_seen_at, last_seen_at,
                      resolved_at, occurrence_count
            """, this::mapAlert, eventType, severity, summary);
    }

    @Transactional
    public void resolve(String eventType) {
        if (eventType == null || eventType.isBlank()) throw new IllegalArgumentException("eventType 不能为空");
        jdbc.update("""
            UPDATE duno_backup_operational_alert
               SET status = 'RESOLVED', resolved_at = CURRENT_TIMESTAMP
             WHERE event_type = ? AND status = 'OPEN'
            """, eventType);
    }

    @Transactional(readOnly = true)
    public List<Alert> history(int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        return jdbc.query("""
            SELECT id, event_type, severity, status, summary, first_seen_at, last_seen_at,
                   resolved_at, occurrence_count
              FROM duno_backup_operational_alert
             ORDER BY last_seen_at DESC, id DESC LIMIT ?
            """, this::mapAlert, limit);
    }

    private Alert mapAlert(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new Alert(rs.getLong("id"), rs.getString("event_type"), rs.getString("severity"),
                rs.getString("status"), rs.getString("summary"),
                rs.getTimestamp("first_seen_at").toInstant(), rs.getTimestamp("last_seen_at").toInstant(),
                rs.getTimestamp("resolved_at") == null ? null : rs.getTimestamp("resolved_at").toInstant(),
                rs.getLong("occurrence_count"));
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
            Instant firstSeenAt, Instant lastSeenAt, Instant resolvedAt, long occurrenceCount) { }
}
