package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** Enforces one acknowledgement and one resolution SLA escalation per alert lifecycle. */
@Service
public class BackupOperationalAlertSlaService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;
    private final Duration infoAcknowledgement;
    private final Duration warningAcknowledgement;
    private final Duration criticalAcknowledgement;
    private final Duration infoResolution;
    private final Duration warningResolution;
    private final Duration criticalResolution;

    public BackupOperationalAlertSlaService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
            UserDataScopeService dataScopes,
            @Value("${duno.backup.alert.sla.acknowledgement.info:PT30M}") Duration infoAcknowledgement,
            @Value("${duno.backup.alert.sla.acknowledgement.warning:PT15M}") Duration warningAcknowledgement,
            @Value("${duno.backup.alert.sla.acknowledgement.critical:PT5M}") Duration criticalAcknowledgement,
            @Value("${duno.backup.alert.sla.resolution.info:PT8H}") Duration infoResolution,
            @Value("${duno.backup.alert.sla.resolution.warning:PT4H}") Duration warningResolution,
            @Value("${duno.backup.alert.sla.resolution.critical:PT1H}") Duration criticalResolution) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
        this.infoAcknowledgement = positive(infoAcknowledgement, "info acknowledgement");
        this.warningAcknowledgement = positive(warningAcknowledgement, "warning acknowledgement");
        this.criticalAcknowledgement = positive(criticalAcknowledgement, "critical acknowledgement");
        this.infoResolution = positive(infoResolution, "info resolution");
        this.warningResolution = positive(warningResolution, "warning resolution");
        this.criticalResolution = positive(criticalResolution, "critical resolution");
    }

    @Transactional
    public int escalateOverdueAlerts() {
        return jdbc.update("""
            WITH candidates AS (
                SELECT a.id, a.status, a.severity,
                       CASE WHEN a.status = 'OPEN' THEN 'ACKNOWLEDGEMENT' ELSE 'RESOLUTION' END AS stage,
                       CASE WHEN a.status = 'OPEN'
                            THEN CASE a.severity WHEN 'CRITICAL' THEN ? WHEN 'WARNING' THEN ? ELSE ? END
                            ELSE CASE a.severity WHEN 'CRITICAL' THEN ? WHEN 'WARNING' THEN ? ELSE ? END
                       END AS threshold_ms,
                       CASE WHEN a.status = 'OPEN' THEN a.first_seen_at ELSE a.acknowledged_at END
                           + (CASE WHEN a.status = 'OPEN'
                                   THEN CASE a.severity WHEN 'CRITICAL' THEN ? WHEN 'WARNING' THEN ? ELSE ? END
                                   ELSE CASE a.severity WHEN 'CRITICAL' THEN ? WHEN 'WARNING' THEN ? ELSE ? END
                              END) * INTERVAL '1 millisecond' AS due_at
                  FROM duno_backup_operational_alert a
                 WHERE a.status IN ('OPEN', 'ACKNOWLEDGED')
                   AND CURRENT_TIMESTAMP >=
                       (CASE WHEN a.status = 'OPEN' THEN a.first_seen_at ELSE a.acknowledged_at END)
                       + (CASE WHEN a.status = 'OPEN'
                               THEN CASE a.severity WHEN 'CRITICAL' THEN ? WHEN 'WARNING' THEN ? ELSE ? END
                               ELSE CASE a.severity WHEN 'CRITICAL' THEN ? WHEN 'WARNING' THEN ? ELSE ? END
                          END) * INTERVAL '1 millisecond'
                   AND NOT EXISTS (
                       SELECT 1 FROM duno_backup_operational_alert_escalation e
                        WHERE e.alert_id = a.id
                          AND e.stage = CASE WHEN a.status = 'OPEN' THEN 'ACKNOWLEDGEMENT' ELSE 'RESOLUTION' END
                   )
                 ORDER BY due_at, a.id
                 LIMIT 100
                 FOR UPDATE OF a SKIP LOCKED
            ), updated AS (
                UPDATE duno_backup_operational_alert a
                   SET severity = CASE a.severity WHEN 'INFO' THEN 'WARNING'
                                                  WHEN 'WARNING' THEN 'CRITICAL' ELSE 'CRITICAL' END,
                       sla_escalation_count = a.sla_escalation_count + 1,
                       last_sla_escalated_at = CURRENT_TIMESTAMP
                  FROM candidates c
                 WHERE a.id = c.id AND a.status = c.status AND a.severity = c.severity
                RETURNING a.id, a.assignee_user_id, c.stage, c.severity AS severity_before, a.severity AS severity_after,
                          c.threshold_ms, c.due_at
            )
            INSERT INTO duno_backup_operational_alert_escalation
                (alert_id, stage, severity_before, severity_after, threshold_ms, due_at, assignee_user_id)
            SELECT id, stage, severity_before, severity_after, threshold_ms, due_at, assignee_user_id
              FROM updated
            ON CONFLICT (alert_id, stage) DO NOTHING
            """,
            millis(criticalAcknowledgement), millis(warningAcknowledgement), millis(infoAcknowledgement),
            millis(criticalResolution), millis(warningResolution), millis(infoResolution),
            millis(criticalAcknowledgement), millis(warningAcknowledgement), millis(infoAcknowledgement),
            millis(criticalResolution), millis(warningResolution), millis(infoResolution),
            millis(criticalAcknowledgement), millis(warningAcknowledgement), millis(infoAcknowledgement),
            millis(criticalResolution), millis(warningResolution), millis(infoResolution));
    }

    @Transactional(readOnly = true)
    public List<AssigneePerformance> performance(int limit) {
        requireAllScope();
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit 必须在1到100之间");
        return jdbc.query("""
            WITH action_stats AS (
                SELECT x.assignee_user_id AS user_id,
                       COUNT(*) FILTER (WHERE x.action IN ('ASSIGNED', 'REASSIGNED')) AS assigned_count,
                       COUNT(*) FILTER (WHERE x.action = 'ACKNOWLEDGED') AS acknowledged_count,
                       COUNT(*) FILTER (WHERE x.action = 'RESOLVED') AS resolved_count,
                       COUNT(*) FILTER (WHERE x.action = 'ACKNOWLEDGED'
                           AND NOT EXISTS (SELECT 1 FROM duno_backup_operational_alert_escalation e
                                            WHERE e.alert_id = x.alert_id AND e.stage = 'ACKNOWLEDGEMENT'))
                           AS acknowledgement_sla_met_count,
                       COUNT(*) FILTER (WHERE x.action = 'RESOLVED'
                           AND NOT EXISTS (SELECT 1 FROM duno_backup_operational_alert_escalation e
                                            WHERE e.alert_id = x.alert_id AND e.stage = 'RESOLUTION'))
                           AS resolution_sla_met_count,
                       AVG(EXTRACT(EPOCH FROM (x.created_at - a.first_seen_at)) * 1000)
                           FILTER (WHERE x.action = 'ACKNOWLEDGED') AS average_acknowledgement_ms,
                       AVG(EXTRACT(EPOCH FROM (x.created_at - a.first_seen_at)) * 1000)
                           FILTER (WHERE x.action = 'RESOLVED') AS average_resolution_ms
                  FROM duno_backup_operational_alert_action x
                  JOIN duno_backup_operational_alert a ON a.id = x.alert_id
                 WHERE x.assignee_user_id IS NOT NULL
                   AND x.created_at >= CURRENT_TIMESTAMP - INTERVAL '30 days'
                 GROUP BY x.assignee_user_id
            ), escalation_stats AS (
                SELECT assignee_user_id AS user_id,
                       COUNT(*) FILTER (WHERE stage = 'ACKNOWLEDGEMENT') AS acknowledgement_sla_breach_count,
                       COUNT(*) FILTER (WHERE stage = 'RESOLUTION') AS resolution_sla_breach_count
                  FROM duno_backup_operational_alert_escalation
                 WHERE assignee_user_id IS NOT NULL
                   AND escalated_at >= CURRENT_TIMESTAMP - INTERVAL '30 days'
                 GROUP BY assignee_user_id
            ), workload AS (
                SELECT assignee_user_id AS user_id,
                       COUNT(*) FILTER (WHERE status = 'OPEN') AS open_workload_count,
                       COUNT(*) FILTER (WHERE status = 'ACKNOWLEDGED') AS acknowledged_workload_count
                  FROM duno_backup_operational_alert
                 WHERE assignee_user_id IS NOT NULL AND status <> 'RESOLVED'
                 GROUP BY assignee_user_id
            ), participants AS (
                SELECT user_id FROM action_stats
                UNION SELECT user_id FROM escalation_stats
                UNION SELECT user_id FROM workload
            )
            SELECT u.id AS user_id, u.username, u.display_name,
                   COALESCE(w.open_workload_count, 0) AS open_workload_count,
                   COALESCE(w.acknowledged_workload_count, 0) AS acknowledged_workload_count,
                   COALESCE(a.assigned_count, 0) AS assigned_count,
                   COALESCE(a.acknowledged_count, 0) AS acknowledged_count,
                   COALESCE(a.resolved_count, 0) AS resolved_count,
                   COALESCE(a.acknowledgement_sla_met_count, 0) AS acknowledgement_sla_met_count,
                   COALESCE(e.acknowledgement_sla_breach_count, 0) AS acknowledgement_sla_breach_count,
                   CASE WHEN COALESCE(a.acknowledgement_sla_met_count, 0)
                                  + COALESCE(e.acknowledgement_sla_breach_count, 0) = 0 THEN NULL
                        ELSE 100.0 * COALESCE(a.acknowledgement_sla_met_count, 0)
                             / (COALESCE(a.acknowledgement_sla_met_count, 0) + COALESCE(e.acknowledgement_sla_breach_count, 0))
                   END AS acknowledgement_sla_compliance_percent,
                   COALESCE(a.resolution_sla_met_count, 0) AS resolution_sla_met_count,
                   COALESCE(e.resolution_sla_breach_count, 0) AS resolution_sla_breach_count,
                   CASE WHEN COALESCE(a.resolution_sla_met_count, 0)
                                  + COALESCE(e.resolution_sla_breach_count, 0) = 0 THEN NULL
                        ELSE 100.0 * COALESCE(a.resolution_sla_met_count, 0)
                             / (COALESCE(a.resolution_sla_met_count, 0) + COALESCE(e.resolution_sla_breach_count, 0))
                   END AS resolution_sla_compliance_percent,
                   a.average_acknowledgement_ms, a.average_resolution_ms
              FROM participants p
              JOIN duno_user u ON u.id = p.user_id
              LEFT JOIN action_stats a ON a.user_id = p.user_id
              LEFT JOIN escalation_stats e ON e.user_id = p.user_id
              LEFT JOIN workload w ON w.user_id = p.user_id
             ORDER BY COALESCE(w.open_workload_count, 0) DESC,
                      COALESCE(e.acknowledgement_sla_breach_count, 0)
                        + COALESCE(e.resolution_sla_breach_count, 0) DESC,
                      COALESCE(a.resolved_count, 0) DESC, u.username
             LIMIT ?
            """, (rs, row) -> new AssigneePerformance(
                rs.getLong("user_id"), rs.getString("username"), rs.getString("display_name"),
                rs.getLong("open_workload_count"), rs.getLong("acknowledged_workload_count"),
                rs.getLong("assigned_count"), rs.getLong("acknowledged_count"), rs.getLong("resolved_count"),
                rs.getLong("acknowledgement_sla_met_count"), rs.getLong("acknowledgement_sla_breach_count"),
                nullableDouble(rs, "acknowledgement_sla_compliance_percent"),
                rs.getLong("resolution_sla_met_count"), rs.getLong("resolution_sla_breach_count"),
                nullableDouble(rs, "resolution_sla_compliance_percent"),
                nullableDouble(rs, "average_acknowledgement_ms"), nullableDouble(rs, "average_resolution_ms")),
            limit);
    }

    @Transactional(readOnly = true)
    public List<Escalation> history(long alertId, int limit) {
        requireAllScope();
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (alertId < 1) throw new IllegalArgumentException("告警 ID 无效");
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        return jdbc.query("""
            SELECT id, alert_id, stage, severity_before, severity_after, threshold_ms, due_at, escalated_at
              FROM duno_backup_operational_alert_escalation
             WHERE alert_id = ?
             ORDER BY escalated_at DESC, id DESC LIMIT ?
            """, (rs, row) -> new Escalation(rs.getLong("id"), rs.getLong("alert_id"),
                rs.getString("stage"), rs.getString("severity_before"), rs.getString("severity_after"),
                rs.getLong("threshold_ms"), rs.getTimestamp("due_at").toInstant(),
                rs.getTimestamp("escalated_at").toInstant()), alertId, limit);
    }

    private void requireAllScope() {
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        if (scope == null || !scope.all()) {
            throw new IdentityAccessDeniedException("全平台告警 SLA 统计仅允许 ALL 数据范围账户查看");
        }
    }

    private static Double nullableDouble(java.sql.ResultSet rs, String column)
            throws java.sql.SQLException {
        double value = rs.getDouble(column);
        return rs.wasNull() ? null : value;
    }

    private static Duration positive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()
                || value.compareTo(Duration.ofDays(30)) > 0) {
            throw new IllegalArgumentException("Duno backup alert SLA " + name
                    + " must be positive and no longer than PT720H");
        }
        return value;
    }

    private static long millis(Duration value) {
        try {
            long result = value.toMillis();
            if (result < 1) throw new ArithmeticException("duration below one millisecond");
            return result;
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("Duno backup alert SLA must be at least one millisecond", invalid);
        }
    }

    public record Escalation(long id, long alertId, String stage, String severityBefore,
            String severityAfter, long thresholdMs, Instant dueAt, Instant escalatedAt) { }

    public record AssigneePerformance(long userId, String username, String displayName,
            long openWorkloadCount, long acknowledgedWorkloadCount, long assignedCount,
            long acknowledgedCount, long resolvedCount, long acknowledgementSlaMetCount,
            long acknowledgementSlaBreachCount, Double acknowledgementSlaCompliancePercent,
            long resolutionSlaMetCount, long resolutionSlaBreachCount,
            Double resolutionSlaCompliancePercent, Double averageAcknowledgementMs,
            Double averageResolutionMs) { }
}
