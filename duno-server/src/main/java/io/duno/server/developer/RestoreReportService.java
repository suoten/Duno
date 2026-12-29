package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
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
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;

    public RestoreReportService(JdbcTemplate jdbc, PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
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

        List<RestoreExecutionEvidence> executions = jdbc.query("""
                SELECT id, status, started_by, started_at, completed_at, target_database, detail,
                       progress_stage, last_heartbeat_at, duration_ms, verification_status,
                       verification_completed_at, verified_table_count, verified_migration_version,
                       verification_detail, verification_checks::text AS verification_checks
                  FROM duno_backup_restore_execution
                 WHERE backup_artifact_id = ?
                 ORDER BY id DESC LIMIT ?
                """, (rs, row) -> new RestoreExecutionEvidence(
                rs.getLong("id"), rs.getString("status"), rs.getLong("started_by"),
                rs.getTimestamp("started_at").toInstant(), instant(rs.getTimestamp("completed_at")),
                rs.getString("target_database"), rs.getString("detail"), rs.getString("progress_stage"),
                rs.getTimestamp("last_heartbeat_at").toInstant(), nullableLong(rs, "duration_ms"),
                rs.getString("verification_status"), instant(rs.getTimestamp("verification_completed_at")),
                nullableInteger(rs, "verified_table_count"), rs.getString("verified_migration_version"),
                rs.getString("verification_detail"), readVerificationChecks(rs)), artifactId, limit);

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
                                           String progressStage, Instant lastHeartbeatAt, Long durationMs,
                                           String verificationStatus, Instant verificationCompletedAt,
                                           Integer verifiedTableCount, String verifiedMigrationVersion,
                                           String verificationDetail, JsonNode verificationChecks) { }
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
