package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * Read-only, consolidated evidence view for one backup artifact.
 * System-observed checks and operator-reported rehearsal records remain separate.
 */
@Service
public class RestoreReportService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RESTORE_EXECUTIONS_SQL = """
            SELECT id, status, started_by, started_at, completed_at, target_database, detail,
                   progress_stage, last_heartbeat_at, duration_ms,
                   CASE WHEN status = 'RUNNING' THEN GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (CURRENT_TIMESTAMP - last_heartbeat_at)) * 1000)::BIGINT) ELSE NULL END AS heartbeat_age_ms,
                   verification_status, verification_completed_at, verified_table_count, verified_migration_version,
                   verification_detail, verification_checks::text AS verification_checks
              FROM duno_backup_restore_execution
             WHERE backup_artifact_id = ?
             ORDER BY id DESC LIMIT ?
            """;


    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public RestoreReportService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                 UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional(readOnly = true)
    public RestoreReport report(long artifactId, int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (artifactId < 1 || limit < 1 || limit > 50) {
            throw new IllegalArgumentException("备份记录 ID 无效，报告条数必须在1到50之间");
        }

        ArtifactEvidence artifact;
        try {
            artifact = jdbc.queryForObject("""
                    SELECT id, storage_reference, sha256, size_bytes, backup_kind, status,
                           created_by, created_at, attested_by, attested_at
                      FROM duno_backup_artifact
                     WHERE id = ?
                    """, (rs, row) -> new ArtifactEvidence(
                    rs.getLong("id"), rs.getString("storage_reference"), rs.getString("sha256"),
                    rs.getLong("size_bytes"), rs.getString("backup_kind"), rs.getString("status"),
                    rs.getLong("created_by"), rs.getTimestamp("created_at").toInstant(),
                    nullableLong(rs, "attested_by"), instant(rs.getTimestamp("attested_at"))), artifactId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("备份记录不存在");
        }

        dataScopes.requireUserWithinCurrentScope(artifact.createdBy());

        List<PlatformVerificationEvidence> verifications = jdbc.query("""
                SELECT id, status, observed_sha256, observed_size_bytes, detail, verified_by, verified_at
                  FROM duno_backup_verification
                 WHERE backup_artifact_id = ?
                 ORDER BY id DESC LIMIT 1
                """, (rs, row) -> new PlatformVerificationEvidence(
                rs.getLong("id"), rs.getString("status"), rs.getString("observed_sha256"),
                nullableLong(rs, "observed_size_bytes"), rs.getString("detail"),
                rs.getLong("verified_by"), rs.getTimestamp("verified_at").toInstant()), artifactId);

        List<ArchiveInspectionEvidence> inspections = jdbc.query("""
                SELECT id, status, archive_entries, detail, inspected_by, inspected_at
                  FROM duno_backup_archive_inspection
                 WHERE backup_artifact_id = ?
                 ORDER BY id DESC LIMIT 1
                """, (rs, row) -> new ArchiveInspectionEvidence(
                rs.getLong("id"), rs.getString("status"), nullableLong(rs, "archive_entries"),
                rs.getString("detail"), rs.getLong("inspected_by"),
                rs.getTimestamp("inspected_at").toInstant()), artifactId);

        List<RestoreExecutionEvidence> executions = jdbc.query(RESTORE_EXECUTIONS_SQL, (rs, row) -> {
                    JsonNode checks = readVerificationChecks(rs);
                    return new RestoreExecutionEvidence(
                            rs.getLong("id"), rs.getString("status"), rs.getLong("started_by"),
                            rs.getTimestamp("started_at").toInstant(), instant(rs.getTimestamp("completed_at")),
                            rs.getString("target_database"), rs.getString("detail"), rs.getString("progress_stage"),
                            instant(rs.getTimestamp("last_heartbeat_at")), nullableLong(rs, "duration_ms"),
                            nullableLong(rs, "heartbeat_age_ms"),
                            rs.getString("verification_status"), instant(rs.getTimestamp("verification_completed_at")),
                            nullableInteger(rs, "verified_table_count"), rs.getString("verified_migration_version"),
                            rs.getString("verification_detail"), checks,
                            failureDiagnosis(rs.getString("status"), rs.getString("progress_stage"),
                                    rs.getString("verification_status"), checks));
                }, artifactId, limit);

        List<OperatorRehearsalEvidence> rehearsals = jdbc.query("""
                SELECT id, environment_name, reported_result, evidence_reference, notes,
                       recorded_by, recorded_at
                  FROM duno_restore_rehearsal
                 WHERE backup_artifact_id = ?
                 ORDER BY id DESC LIMIT ?
                """, (rs, row) -> new OperatorRehearsalEvidence(
                rs.getLong("id"), rs.getString("environment_name"), rs.getString("reported_result"),
                rs.getString("evidence_reference"), rs.getString("notes"), rs.getLong("recorded_by"),
                rs.getTimestamp("recorded_at").toInstant()), artifactId, limit);

        return new RestoreReport(artifact, verifications.stream().findFirst().orElse(null),
                inspections.stream().findFirst().orElse(null), executions, rehearsals,
                "文件校验、归档检查和实际恢复执行结果为平台记录；恢复演练结果为操作人员申报并附证据引用。"
                        + "两类证据分开呈现，不将人工申报标记为平台自动验证。");
    }

    static String restoreExecutionsSql() { return RESTORE_EXECUTIONS_SQL; }

    private static JsonNode readVerificationChecks(java.sql.ResultSet rs) throws java.sql.SQLException {
        try { return JSON.readTree(rs.getString("verification_checks")); }
        catch (JsonProcessingException invalidJson) {
            throw new java.sql.SQLException("Stored restore validation evidence is not valid JSON", invalidJson);
        }
    }
    private static Long nullableLong(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        Object value = rs.getObject(column);
        return value == null ? null : ((Number) value).longValue();
    }

    private static Integer nullableInteger(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        Object value = rs.getObject(column);
        return value == null ? null : ((Number) value).intValue();
    }

    private static Instant instant(java.sql.Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    public record ArtifactEvidence(long id, String storageReference, String sha256, long sizeBytes,
                                  String backupKind, String status, long createdBy, Instant createdAt,
                                  Long attestedBy, Instant attestedAt) { }
    public record PlatformVerificationEvidence(long id, String status, String observedSha256,
                                               Long observedSizeBytes, String detail,
                                               long verifiedBy, Instant verifiedAt) { }
    public record ArchiveInspectionEvidence(long id, String status, Long archiveEntries,
                                            String detail, long inspectedBy, Instant inspectedAt) { }
    public record RestoreExecutionEvidence(long id, String status, long startedBy, Instant startedAt,
                                           Instant completedAt, String targetDatabase, String detail,
                                           String progressStage, Instant lastHeartbeatAt, Long durationMs, Long heartbeatAgeMs,
                                           String verificationStatus, Instant verificationCompletedAt,
                                           Integer verifiedTableCount, String verifiedMigrationVersion,
                                           String verificationDetail, JsonNode verificationChecks,
                                           FailureDiagnosis failureDiagnosis) { }
    public record FailureDiagnosis(String category, String recommendedAction,
                                    String affectedTable, String mismatchType) {
        public FailureDiagnosis(String category, String recommendedAction) {
            this(category, recommendedAction, null, null);
        }
    }

    static FailureDiagnosis failureDiagnosis(String status, String stage,
                                              String verificationStatus, JsonNode checks) {
        if (!"FAILED".equals(status)) return null;
        if ("FAILED".equals(verificationStatus) && checks != null && checks.isArray()) {
            for (JsonNode check : checks) {
                if (!"FAILED".equals(check.path("status").asText())) continue;
                String name = check.path("name").asText("");
                if ("migration_version".equals(name))
                    return new FailureDiagnosis("MIGRATION_VERSION_MISMATCH",
                            "核对应用与备份的 Flyway 迁移版本；使用与当前应用版本兼容的完整备份后重新恢复。");
                if ("required_tables".equals(name))
                    return new FailureDiagnosis("REQUIRED_TABLE_MISSING",
                            "检查备份是否完整以及 PostgreSQL 恢复日志；确认目标库包含当前版本要求的核心表。");
                if ("required_operational_tables".equals(name))
                    return new FailureDiagnosis("OPERATIONAL_TABLE_MISSING",
                            "检查备份是否包含当前版本的告警、告警操作审计、SLA 升级和站内通知表；确认迁移版本与备份文件一致后重新恢复。");
                if ("validated_foreign_keys".equals(name))
                    return new FailureDiagnosis("FOREIGN_KEY_VALIDATION_FAILED",
                            "检查恢复目标中的外键约束定义及数据完整性；不要通过禁用约束来绕过验证。");
                if ("audit_hash_chain".equals(name))
                    return new FailureDiagnosis("AUDIT_CHAIN_INTEGRITY_FAILED",
                            "隔离该恢复结果并调查审计链完整性；不要修改或重建审计哈希来掩盖差异。");
                if ("business_snapshot_table_comparison".equals(name)) {
                    String table = check.path("table").asText(null);
                    boolean rowCountMatches = check.path("rowCountMatches").asBoolean(false);
                    boolean sha256Matches = check.path("sha256Matches").asBoolean(false);
                    String mismatchType = !rowCountMatches && !sha256Matches ? "ROW_COUNT_AND_CONTENT"
                            : !rowCountMatches ? "ROW_COUNT" : "CONTENT_HASH";
                    return new FailureDiagnosis("BACKUP_SNAPSHOT_TABLE_MISMATCH",
                            "该表恢复结果与备份时的同一导出快照不一致；核对备份对象、导出过程和恢复目标后重新执行隔离恢复。",
                            table, mismatchType);
                }
                if ("business_snapshot_content_comparison".equals(name))
                    return new FailureDiagnosis("BACKUP_SNAPSHOT_DIGEST_MISSING",
                            "备份快照缺少有效的逐表 SHA-256 基线；不要降级为仅行数验证，应重新生成带完整摘要的备份。");
                if (name.startsWith("business_snapshot_") && !"business_snapshot_comparison".equals(name))
                    return new FailureDiagnosis("BACKUP_SNAPSHOT_BASELINE_MISSING",
                            "备份清单缺少该表的快照基线；确认备份格式与数据库迁移版本匹配，并重新生成完整备份。",
                            name.substring("business_snapshot_".length()), "BASELINE_MISSING");
                if (java.util.Set.of("department_parent", "user_department", "user_role_assignments",
                        "role_permission_grants", "position_department", "user_position_assignments",
                        "security_event_actors", "backup_artifact_owners", "backup_verification_owners",
                        "archive_inspection_owners", "restore_execution_owners", "operator_rehearsal_owners",
                        "backup_alert_owners", "backup_alert_action_references",
                        "backup_alert_escalation_references", "user_notification_references")
                        .contains(name))
                    return new FailureDiagnosis("BUSINESS_INTEGRITY_FAILED",
                            "检查报告中的业务关系失败项及其引用完整性；先追溯数据来源并从可信备份恢复，不要直接删除孤立记录。");
            }
            return new FailureDiagnosis("POST_RESTORE_VALIDATION_FAILED",
                    "查看逐项验证证据，修复数据库结构或数据完整性问题后，在新的隔离目标重新恢复验证。");
        }
        return switch (stage == null ? "" : stage) {
            case "PREPARING" -> new FailureDiagnosis("RESTORE_PREPARATION_FAILED",
                    "检查备份文件可读性、SHA-256 与大小见证、存储目录权限及隔离恢复连接配置。");
            case "RESTORING" -> new FailureDiagnosis("PG_RESTORE_FAILED",
                    "检查 PostgreSQL 客户端与服务端版本、目标库权限和磁盘空间；确认失败事务已回滚后重试。");
            case "VERIFYING" -> new FailureDiagnosis("POST_RESTORE_VALIDATION_FAILED",
                    "检查隔离目标的迁移版本、核心表、约束及业务快照比较结果。");
            default -> new FailureDiagnosis("RESTORE_FAILED",
                    "查看执行阶段与验证证据，确认目标数据库状态后再发起新的隔离恢复任务。");
        };
    }
    public record OperatorRehearsalEvidence(long id, String environmentName, String reportedResult,
                                            String evidenceReference, String notes, long recordedBy,
                                            Instant recordedAt) { }
    public record RestoreReport(ArtifactEvidence artifact,
                                PlatformVerificationEvidence latestPlatformVerification,
                                ArchiveInspectionEvidence latestArchiveInspection,
                                List<RestoreExecutionEvidence> restoreExecutions,
                                List<OperatorRehearsalEvidence> operatorReportedRehearsals,
                                String evidenceInterpretation) { }
}
