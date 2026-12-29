package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;

import java.io.IOException;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Service
public class BackupRetentionService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final String storageRoot;

    public BackupRetentionService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
            @Value("${duno.backup.local-storage-root:}") String storageRoot) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.storageRoot = storageRoot;
    }

    /**
     * Produces a non-destructive retention preview. Artifact manifests and their evidence are
     * append-only, so this service deliberately never deletes files or database records.
     */
    @Transactional(readOnly = true)
    public RetentionPlan preview(int minimumAgeDays, int retainLatestPerKind, int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (minimumAgeDays < 1 || minimumAgeDays > 3650) {
            throw new IllegalArgumentException("minimumAgeDays 必须在1到3650之间");
        }
        if (retainLatestPerKind < 1 || retainLatestPerKind > 100) {
            throw new IllegalArgumentException("retainLatestPerKind 必须在1到100之间");
        }
        if (limit < 1 || limit > 200) {
            throw new IllegalArgumentException("limit 必须在1到200之间");
        }

        List<RetentionCandidate> candidates = jdbc.query("""
            WITH artifact_evidence AS (
                SELECT a.id, a.storage_reference, a.sha256, a.size_bytes, a.backup_kind,
                       a.status, a.created_at,
                       ROW_NUMBER() OVER (
                           PARTITION BY a.backup_kind ORDER BY a.created_at DESC, a.id DESC
                       ) AS retention_rank,
                       (SELECT v.status FROM duno_backup_verification v
                         WHERE v.backup_artifact_id = a.id ORDER BY v.id DESC LIMIT 1)
                           AS latest_verification_status,
                       (SELECT i.status FROM duno_backup_archive_inspection i
                         WHERE i.backup_artifact_id = a.id ORDER BY i.id DESC LIMIT 1)
                           AS latest_archive_status,
                       (SELECT COUNT(*) FROM duno_backup_restore_execution r
                         WHERE r.backup_artifact_id = a.id) AS restore_execution_count
                  FROM duno_backup_artifact a
            ), classified AS (
                SELECT *,
                       CASE
                           WHEN retention_rank <= ? THEN 'KEEP_LATEST'
                           WHEN created_at > CURRENT_TIMESTAMP - (? * INTERVAL '1 day')
                               THEN 'MINIMUM_AGE_NOT_REACHED'
                           WHEN status <> 'ATTESTED' THEN 'NOT_ATTESTED'
                           WHEN COALESCE(latest_verification_status, '') <> 'MATCH'
                               THEN 'VERIFICATION_NOT_MATCH'
                           WHEN COALESCE(latest_archive_status, '') <> 'ARCHIVE_VALID'
                               THEN 'ARCHIVE_NOT_VALID'
                           WHEN restore_execution_count > 0 THEN 'RESTORE_HISTORY_EXISTS'
                           WHEN storage_reference NOT LIKE 'local://%' THEN 'UNSUPPORTED_STORAGE'
                           ELSE 'ELIGIBLE_PREVIEW_ONLY'
                       END AS retention_reason
                  FROM artifact_evidence
            )
            SELECT id, storage_reference, sha256, size_bytes, backup_kind, status, created_at,
                   retention_rank, latest_verification_status, latest_archive_status,
                   restore_execution_count, retention_reason
              FROM classified
             ORDER BY (retention_reason = 'ELIGIBLE_PREVIEW_ONLY') DESC, created_at DESC, id DESC
             LIMIT ?
            """, (rs, rowNum) -> new RetentionCandidate(
                rs.getLong("id"), rs.getString("storage_reference"), rs.getString("sha256"),
                rs.getLong("size_bytes"), rs.getString("backup_kind"), rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(), rs.getLong("retention_rank"),
                rs.getString("latest_verification_status"), rs.getString("latest_archive_status"),
                rs.getLong("restore_execution_count"), rs.getString("retention_reason"),
                "ELIGIBLE_PREVIEW_ONLY".equals(rs.getString("retention_reason"))
            ), retainLatestPerKind, minimumAgeDays, limit);

        candidates = candidates.stream().map(this::revalidateCandidateFile).toList();

        Long totalArtifacts = jdbc.queryForObject(
                "SELECT COUNT(*) FROM duno_backup_artifact", Long.class);
        long eligible = candidates.stream().filter(RetentionCandidate::eligible).count();
        return new RetentionPlan(minimumAgeDays, retainLatestPerKind,
                totalArtifacts == null ? 0 : totalArtifacts, candidates.size(), eligible,
                Instant.now(), candidates,
                "仅为清理候选预览，不会删除备份文件或审计记录。只有本地文件、完整性校验 MATCH、归档检查 ARCHIVE_VALID、已提交见证且没有恢复历史的旧备份才会列为候选。");
    }

    private RetentionCandidate revalidateCandidateFile(RetentionCandidate candidate) {
        if (!candidate.eligible()) return candidate;
        if (storageRoot == null || storageRoot.isBlank()) return candidate.withReason("FILE_UNAVAILABLE", false);
        try {
            Path root = Path.of(storageRoot).toRealPath();
            if (!candidate.storageReference().startsWith("local://")) return candidate.withReason("UNSUPPORTED_STORAGE", false);
            Path target = BackupArtifactVerificationService.resolveTarget(root, candidate.storageReference().substring("local://".length()));
            BackupArtifactVerificationService.FileDigest digest = BackupArtifactVerificationService.digest(target);
            if (digest.sizeBytes() != candidate.sizeBytes() || !digest.sha256().equalsIgnoreCase(candidate.sha256())) return candidate.withReason("FILE_CONTENT_MISMATCH", false);
            return candidate;
        } catch (IOException | NoSuchAlgorithmException | RuntimeException unavailable) {
            return candidate.withReason("FILE_UNAVAILABLE", false);
        }
    }

    public record RetentionPlan(int minimumAgeDays, int retainLatestPerKind, long totalArtifacts,
                                int returnedArtifacts, long eligibleCandidateCount, Instant evaluatedAt,
                                List<RetentionCandidate> candidates, String safetyNote) { }

    public record RetentionCandidate(long artifactId, String storageReference, String sha256,
                                     long sizeBytes, String backupKind, String artifactStatus,
                                     Instant createdAt, long retentionRank,
                                     String latestVerificationStatus, String latestArchiveStatus,
                                     long restoreExecutionCount, String reason, boolean eligible) {
        private RetentionCandidate withReason(String nextReason, boolean nextEligible) {
            return new RetentionCandidate(artifactId, storageReference, sha256, sizeBytes, backupKind,
                    artifactStatus, createdAt, retentionRank, latestVerificationStatus,
                    latestArchiveStatus, restoreExecutionCount, nextReason, nextEligible);
        }
    }
}
