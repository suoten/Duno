package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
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
    private final Duration infoAcknowledgement;
    private final Duration warningAcknowledgement;
    private final Duration criticalAcknowledgement;
    private final Duration infoResolution;
    private final Duration warningResolution;
    private final Duration criticalResolution;

    public BackupOperationalAlertSlaService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
            @Value("${duno.backup.alert.sla.acknowledgement.info:PT30M}") Duration infoAcknowledgement,
            @Value("${duno.backup.alert.sla.acknowledgement.warning:PT15M}") Duration warningAcknowledgement,
            @Value("${duno.backup.alert.sla.acknowledgement.critical:PT5M}") Duration criticalAcknowledgement,
            @Value("${duno.backup.alert.sla.resolution.info:PT8H}") Duration infoResolution,
            @Value("${duno.backup.alert.sla.resolution.warning:PT4H}") Duration warningResolution,
            @Value("${duno.backup.alert.sla.resolution.critical:PT1H}") Duration criticalResolution) {
        this.jdbc = jdbc;
        this.authorization = authorization;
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
                RETURNING a.id, c.stage, c.severity AS severity_before, a.severity AS severity_after,
                          c.threshold_ms, c.due_at
            )
            INSERT INTO duno_backup_operational_alert_escalation
                (alert_id, stage, severity_before, severity_after, threshold_ms, due_at)
            SELECT id, stage, severity_before, severity_after, threshold_ms, due_at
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
    public List<Escalation> history(long alertId, int limit) {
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
}
