package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.List;

@Service
public class BackupRetentionReservationService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;
    private final String storageRoot;

    public BackupRetentionReservationService(JdbcTemplate jdbc,
            PermissionAuthorizationService authorization, UserDataScopeService dataScopes,
            @Value("${duno.backup.local-storage-root:}") String storageRoot) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
        this.storageRoot = storageRoot;
    }

    @Transactional
    public Reservation reserve(long artifactId, long evaluationId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (artifactId < 1) throw new IllegalArgumentException("备份记录 ID 无效");
        if (evaluationId < 1) throw new IllegalArgumentException("保留策略评估 ID 无效");
        if (storageRoot == null || storageRoot.isBlank()) {
            throw new IllegalStateException("尚未配置 DUNO_BACKUP_LOCAL_STORAGE_ROOT");
        }
        long actor = actorId();
        requireArtifactWithinCurrentScope(artifactId);
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(730202)", Object.class);
        String backupKind;
        try {
            backupKind = jdbc.queryForObject("""
                SELECT backup_kind FROM duno_backup_artifact WHERE id = ? FOR UPDATE
                """, String.class, artifactId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("备份记录不存在");
        }
        Long evaluationPolicyVersion;
        try {
            evaluationPolicyVersion = jdbc.queryForObject("""
                SELECT policy_version FROM duno_backup_retention_evaluation
                 WHERE id = ? AND status = 'SUCCEEDED'
                   AND candidate_snapshot @> to_jsonb(?::bigint)
                 FOR SHARE
                """, Long.class, evaluationId, artifactId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalStateException("评估不存在、未成功，或该备份不在本次文件校验合格候选清单中");
        }
        Long policyVersion = jdbc.queryForObject(
                "SELECT MAX(version) FROM duno_backup_retention_policy_version", Long.class);
        if (policyVersion == null) throw new IllegalStateException("备份保留策略尚未初始化");
        if (!policyVersion.equals(evaluationPolicyVersion)) {
            throw new IllegalStateException("评估使用的策略版本已过期，请重新运行保留策略评估");
        }
        PolicyRule policy;
        try {
            policy = jdbc.queryForObject("""
                SELECT minimum_age_days, retain_latest_per_kind
                  FROM duno_backup_retention_policy_rule
                 WHERE policy_version = ? AND backup_kind = ?
                """, (rs, rowNum) -> new PolicyRule(rs.getInt("minimum_age_days"),
                    rs.getInt("retain_latest_per_kind")), policyVersion, backupKind);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalStateException("当前备份类型没有有效保留策略");
        }
        int minimumAgeDays = policy.minimumAgeDays();
        int retainLatestPerKind = policy.retainLatestPerKind();
        Artifact artifact;
        try {
            artifact = jdbc.queryForObject("""
                SELECT a.storage_reference, a.sha256, a.size_bytes
                  FROM duno_backup_artifact a
                 WHERE a.id = ? AND a.status = 'ATTESTED'
                   AND a.created_at <= CURRENT_TIMESTAMP - (? * INTERVAL '1 day')
                   AND (SELECT COUNT(*) FROM duno_backup_artifact newer
                         WHERE newer.backup_kind = a.backup_kind
                           AND (newer.created_at, newer.id) > (a.created_at, a.id)) >= ?
                   AND COALESCE((SELECT v.status FROM duno_backup_verification v
                         WHERE v.backup_artifact_id = a.id ORDER BY v.id DESC LIMIT 1), '') = 'MATCH'
                   AND COALESCE((SELECT i.status FROM duno_backup_archive_inspection i
                         WHERE i.backup_artifact_id = a.id ORDER BY i.id DESC LIMIT 1), '') = 'ARCHIVE_VALID'
                   AND NOT EXISTS (SELECT 1 FROM duno_backup_restore_execution r
                         WHERE r.backup_artifact_id = a.id)
                 FOR UPDATE OF a
                """, (rs, rowNum) -> new Artifact(rs.getString("storage_reference"),
                    rs.getString("sha256"), rs.getLong("size_bytes")),
                artifactId, minimumAgeDays, retainLatestPerKind);
        } catch (EmptyResultDataAccessException ineligible) {
            throw new IllegalStateException("备份不满足保留策略或缺少最新文件校验、归档检查证据，不能建立清理预留");
        }
        verifyCurrentFile(artifact);
        Reservation saved = jdbc.queryForObject("""
            INSERT INTO duno_backup_retention_reservation
                (backup_artifact_id, status, reserved_by, minimum_age_days, retain_latest_per_kind, policy_source, policy_version, evaluation_id)
            VALUES (?, 'RESERVED', ?, ?, ?, 'VERSIONED', ?, ?)
            RETURNING id, backup_artifact_id, status, reserved_by, reserved_at, released_by, released_at,
                      minimum_age_days, retain_latest_per_kind, policy_source, policy_version, evaluation_id
            """, RESERVATION_MAPPER, artifactId, actor, minimumAgeDays, retainLatestPerKind, policyVersion, evaluationId);
        audit(actor, artifactId, saved.id(), "BACKUP_RETENTION_RESERVED", minimumAgeDays, retainLatestPerKind,
                "VERSIONED", policyVersion, evaluationId);
        return saved;
    }

    @Transactional
    public Reservation release(long reservationId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (reservationId < 1) throw new IllegalArgumentException("清理预留 ID 无效");
        long actor = actorId();
        Reservation current;
        try {
            current = jdbc.queryForObject("""
                SELECT id, backup_artifact_id, status, reserved_by, reserved_at, released_by, released_at,
                       minimum_age_days, retain_latest_per_kind, policy_source, policy_version, evaluation_id
                  FROM duno_backup_retention_reservation WHERE id = ? FOR UPDATE
                """, RESERVATION_MAPPER, reservationId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("清理预留记录不存在");
        }
        requireArtifactWithinCurrentScope(current.artifactId());
        if (!"RESERVED".equals(current.status())) {
            throw new IllegalStateException("清理预留已经释放，不能重复变更");
        }
        Boolean quarantineActive = jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM duno_backup_quarantine
                            WHERE retention_reservation_id = ?
                              AND status IN ('PENDING', 'QUARANTINED', 'RESTORING'))
            """, Boolean.class, reservationId);
        if (Boolean.TRUE.equals(quarantineActive)) {
            throw new IllegalStateException("备份文件正在隔离或处于隔离状态，不能单独释放清理预留");
        }
        int updated = jdbc.update("""
            UPDATE duno_backup_retention_reservation
               SET status = 'RELEASED', released_by = ?, released_at = CURRENT_TIMESTAMP
             WHERE id = ? AND status = 'RESERVED'
            """, actor, reservationId);
        if (updated != 1) throw new IllegalStateException("清理预留状态已发生变化，请重新读取");
        audit(actor, current.artifactId(), reservationId, "BACKUP_RETENTION_RESERVATION_RELEASED",
                current.minimumAgeDays(), current.retainLatestPerKind(), current.policySource(), current.policyVersion(),
                current.evaluationId());
        return jdbc.queryForObject("""
            SELECT id, backup_artifact_id, status, reserved_by, reserved_at, released_by, released_at,
                       minimum_age_days, retain_latest_per_kind, policy_source, policy_version, evaluation_id
              FROM duno_backup_retention_reservation WHERE id = ?
            """, RESERVATION_MAPPER, reservationId);
    }

    @Transactional(readOnly = true)
    public List<Reservation> list(int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        if (scope == null) throw new IdentityAccessDeniedException("无法解析当前账户数据范围，已拒绝访问");
        return jdbc.query("""
            WITH RECURSIVE actor_department_tree(id) AS (
                SELECT id FROM duno_department WHERE id = ?
                UNION
                SELECT child.id FROM duno_department child
                  JOIN actor_department_tree parent ON child.parent_id = parent.id
                 WHERE child.status = 'ACTIVE'
            )
            SELECT r.id, r.backup_artifact_id, r.status, r.reserved_by, r.reserved_at,
                   r.released_by, r.released_at, r.minimum_age_days, r.retain_latest_per_kind,
                   r.policy_source, r.policy_version, r.evaluation_id
              FROM duno_backup_retention_reservation r
              JOIN duno_backup_artifact a ON a.id = r.backup_artifact_id
              JOIN duno_user owner ON owner.id = a.created_by
             WHERE (? = TRUE OR owner.id = ?
                    OR (? = TRUE AND owner.department_id = ?)
                    OR (? = TRUE AND owner.department_id IN (SELECT id FROM actor_department_tree)))
             ORDER BY r.id DESC LIMIT ?
            """, RESERVATION_MAPPER, scope.departmentId(), scope.all(), scope.actorId(),
                scope.department(), scope.departmentId(), scope.departmentTree(), limit);
    }

    private void requireArtifactWithinCurrentScope(long artifactId) {
        Long creatorId;
        try {
            creatorId = jdbc.queryForObject(
                    "SELECT created_by FROM duno_backup_artifact WHERE id = ?", Long.class, artifactId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("备份记录不存在");
        }
        if (creatorId == null) throw new IdentityAccessDeniedException("备份记录缺少有效创建者，已拒绝访问");
        dataScopes.requireUserWithinCurrentScope(creatorId);
    }

    private void verifyCurrentFile(Artifact artifact) {
        try {
            if (artifact.storageReference() == null || !artifact.storageReference().startsWith("local://")) {
                throw new IllegalArgumentException("仅支持本地备份文件清理预留");
            }
            Path root = Path.of(storageRoot).toRealPath();
            Path target = BackupArtifactVerificationService.resolveTarget(root,
                    artifact.storageReference().substring("local://".length()));
            BackupArtifactVerificationService.FileDigest digest = BackupArtifactVerificationService.digest(target);
            if (digest.sizeBytes() != artifact.sizeBytes()
                    || !digest.sha256().equalsIgnoreCase(artifact.sha256())) {
                throw new IllegalStateException("备份文件当前摘要或大小与见证清单不一致，拒绝建立清理预留");
            }
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("无法重新读取备份文件，拒绝建立清理预留", failure);
        }
    }

    private long actorId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated()
                || auth.getName() == null || auth.getName().isBlank() || "anonymousUser".equals(auth.getName())) {
            throw new IdentityAccessDeniedException("需要有效的登录身份");
        }
        try {
            Long id = jdbc.queryForObject(
                    "SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                    Long.class, auth.getName());
            if (id == null) throw new IdentityAccessDeniedException("当前操作者账户不可用");
            return id;
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("当前操作者账户不可用");
        }
    }

    private void audit(long actor, long artifactId, long reservationId, String event,
                        Integer minimumAgeDaysForAudit, Integer retainLatestPerKindForAudit, String policySourceForAudit,
                        Long policyVersionForAudit, Long evaluationIdForAudit) {
        jdbc.update("""
            INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
            VALUES (?, ?, ?, jsonb_build_object('backupArtifactId', ?, 'reservationId', ?,
                'minimumAgeDays', ?, 'retainLatestPerKind', ?, 'policySource', ?, 'policyVersion', ?,
                'evaluationId', ?, 'verificationMode', 'PLATFORM_FILE_READ'))
            """, event, actor, actor, artifactId, reservationId,
                minimumAgeDaysForAudit, retainLatestPerKindForAudit, policySourceForAudit, policyVersionForAudit,
                evaluationIdForAudit);
    }

    private static final RowMapper<Reservation> RESERVATION_MAPPER = (rs, rowNum) -> {
        long releasedBy = rs.getLong("released_by");
        Long releaser = rs.wasNull() ? null : releasedBy;
        java.sql.Timestamp releasedAt = rs.getTimestamp("released_at");
        String policySource = rs.getString("policy_source");
        long version = rs.getLong("policy_version");
        Long policyVersion = rs.wasNull() ? null : version;
        boolean recorded = "RECORDED".equals(policySource) || "VERSIONED".equals(policySource);
        return new Reservation(rs.getLong("id"), rs.getLong("backup_artifact_id"),
                rs.getString("status"), rs.getLong("reserved_by"),
                rs.getTimestamp("reserved_at").toInstant(), releaser,
                releasedAt == null ? null : releasedAt.toInstant(),
                recorded ? rs.getInt("minimum_age_days") : null,
                recorded ? rs.getInt("retain_latest_per_kind") : null, policySource, policyVersion,
                rs.getObject("evaluation_id") == null ? null : rs.getLong("evaluation_id"));
    };

    record Artifact(String storageReference, String sha256, long sizeBytes) { }
    record PolicyRule(int minimumAgeDays, int retainLatestPerKind) { }
    public record Reservation(long id, long artifactId, String status, long reservedBy,
                              Instant reservedAt, Long releasedBy, Instant releasedAt,
                              Integer minimumAgeDays, Integer retainLatestPerKind, String policySource, Long policyVersion,
                              Long evaluationId) { }
}
