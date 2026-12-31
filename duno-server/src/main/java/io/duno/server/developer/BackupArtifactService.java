package io.duno.server.developer;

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

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Stores backup artifact manifests and operator attestations only.
 * It never reads backup bytes or claims to execute a backup/restore operation.
 */
@Service
public class BackupArtifactService {
    private static final Pattern SHA256 = Pattern.compile("[a-fA-F0-9]{64}");
    private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/-]{0,511}");

    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public BackupArtifactService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                 UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional
    public BackupArtifact register(String reference, String sha256, long sizeBytes, String backupKind) {
        return register(reference, sha256, sizeBytes, backupKind, null);
    }

    @Transactional
    public BackupArtifact register(String reference, String sha256, long sizeBytes, String backupKind,
                                   String businessSnapshotJson) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        validateManifest(reference, sha256, sizeBytes, backupKind);
        long actor = actorId();
        BackupArtifact artifact = jdbc.queryForObject("""
                INSERT INTO duno_backup_artifact
                    (storage_reference, sha256, size_bytes, backup_kind, status, created_by, business_snapshot)
                VALUES (?, lower(?), ?, ?, 'REGISTERED', ?, ?::jsonb)
                RETURNING id, storage_reference, sha256, size_bytes, backup_kind, status,
                          created_by, created_at, attested_by, attested_at, observed_sha256,
                          observed_size_bytes
                """, (rs, rowNum) -> map(rs), reference, sha256, sizeBytes,
                backupKind.toUpperCase(Locale.ROOT), actor, businessSnapshotJson);
        audit(actor, artifact.id(), "BACKUP_ARTIFACT_REGISTERED");
        return artifact;
    }

    @Transactional(readOnly = true)
    public List<BackupArtifact> list(int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        return jdbc.query("""
                WITH RECURSIVE actor_department_tree(id) AS (
                    SELECT id FROM duno_department WHERE id = ?
                    UNION
                    SELECT child.id FROM duno_department child
                    JOIN actor_department_tree parent ON child.parent_id = parent.id
                    WHERE child.status = 'ACTIVE'
                )
                SELECT a.id, a.storage_reference, a.sha256, a.size_bytes, a.backup_kind, a.status,
                       a.created_by, a.created_at, a.attested_by, a.attested_at, a.observed_sha256,
                       a.observed_size_bytes
                  FROM duno_backup_artifact a
                  JOIN duno_user creator_user ON creator_user.id = a.created_by
                 WHERE (? = TRUE OR a.created_by = ?
                        OR (? = TRUE AND creator_user.department_id = ?)
                        OR (? = TRUE AND creator_user.department_id IN (SELECT id FROM actor_department_tree)))
                 ORDER BY a.id DESC
                 LIMIT ?
                """, (rs, rowNum) -> map(rs), scope.departmentId(), scope.all(), scope.actorId(),
                scope.department(), scope.departmentId(), scope.departmentTree(), limit);
    }

    @Transactional
    public BackupAttestation attest(long artifactId, String observedSha256, long observedSizeBytes) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (artifactId < 1) throw new IllegalArgumentException("备份记录 ID 无效");
        if (observedSha256 == null || !SHA256.matcher(observedSha256).matches()
                || observedSizeBytes < 1) {
            throw new IllegalArgumentException("观测摘要必须为64位 SHA-256，文件大小必须大于0");
        }
        long actor = actorId();
        BackupArtifact current = findForUpdate(artifactId);
        dataScopes.requireUserWithinCurrentScope(current.createdBy());
        if (!"REGISTERED".equals(current.status())) {
            throw new IllegalStateException("只有 REGISTERED 状态的备份记录可以提交完整性见证");
        }
        boolean matches = current.sha256().equalsIgnoreCase(observedSha256)
                && current.sizeBytes() == observedSizeBytes;
        String status = matches ? "ATTESTED" : "MISMATCH";
        jdbc.update("""
                UPDATE duno_backup_artifact
                   SET status = ?, attested_by = ?, attested_at = CURRENT_TIMESTAMP,
                       observed_sha256 = lower(?), observed_size_bytes = ?
                 WHERE id = ? AND status = 'REGISTERED'
                """, status, actor, observedSha256, observedSizeBytes, artifactId);
        audit(actor, artifactId, matches ? "BACKUP_ARTIFACT_ATTESTED_MATCH"
                : "BACKUP_ARTIFACT_ATTESTED_MISMATCH");
        return new BackupAttestation(artifactId, status, matches,
                "仅比较操作者提交的摘要与大小；平台尚未读取备份文件字节，不能视为独立文件验证或可恢复性证明");
    }

    private BackupArtifact findForUpdate(long id) {
        try {
            return jdbc.queryForObject("""
                    SELECT id, storage_reference, sha256, size_bytes, backup_kind, status,
                           created_by, created_at, attested_by, attested_at, observed_sha256,
                           observed_size_bytes
                      FROM duno_backup_artifact WHERE id = ? FOR UPDATE
                    """, (rs, rowNum) -> map(rs), id);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("备份记录不存在");
        }
    }

    private static BackupArtifact map(java.sql.ResultSet rs) throws java.sql.SQLException {
        long attestedBy = rs.getLong("attested_by");
        Long attester = rs.wasNull() ? null : attestedBy;
        java.sql.Timestamp attestedAt = rs.getTimestamp("attested_at");
        long observedSize = rs.getLong("observed_size_bytes");
        Long observedBytes = rs.wasNull() ? null : observedSize;
        return new BackupArtifact(rs.getLong("id"), rs.getString("storage_reference"),
                rs.getString("sha256"), rs.getLong("size_bytes"), rs.getString("backup_kind"),
                rs.getString("status"), rs.getLong("created_by"),
                rs.getTimestamp("created_at").toInstant(), attester,
                attestedAt == null ? null : attestedAt.toInstant(),
                rs.getString("observed_sha256"), observedBytes);
    }

    private void audit(long actor, long artifactId, String event) {
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES (?, ?, ?, jsonb_build_object('backupArtifactId', ?, 'verificationMode', 'OPERATOR_ATTESTATION'))
                """, event, actor, actor, artifactId);
    }

    private long actorId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated()
                || auth.getName() == null || auth.getName().isBlank() || "anonymousUser".equals(auth.getName())) {
            throw new io.duno.server.identity.IdentityAccessDeniedException("需要有效的登录身份");
        }
        try {
            Long id = jdbc.queryForObject(
                    "SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                    Long.class, auth.getName());
            if (id == null) throw new io.duno.server.identity.IdentityAccessDeniedException("当前操作者账户不可用");
            return id;
        } catch (EmptyResultDataAccessException missing) {
            throw new io.duno.server.identity.IdentityAccessDeniedException("当前操作者账户不可用");
        }
    }

    static void validateManifest(String reference, String sha256, long sizeBytes, String backupKind) {
        if (reference == null || !REFERENCE.matcher(reference).matches() || reference.contains("..")) {
            throw new IllegalArgumentException("存储引用格式无效");
        }
        if (sha256 == null || !SHA256.matcher(sha256).matches()) {
            throw new IllegalArgumentException("SHA-256 必须为64位十六进制字符串");
        }
        if (sizeBytes < 1) throw new IllegalArgumentException("备份大小必须大于0");
        if (backupKind == null || !List.of("FULL", "INCREMENTAL", "SNAPSHOT")
                .contains(backupKind.toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("备份类型不受支持");
        }
    }

    public record BackupArtifact(long id, String storageReference, String sha256, long sizeBytes,
                                String backupKind, String status, long createdBy, Instant createdAt,
                                Long attestedBy, Instant attestedAt, String observedSha256,
                                Long observedSizeBytes) { }
    public record BackupAttestation(long artifactId, String status, boolean metadataMatches,
                                    String limitation) { }
}
