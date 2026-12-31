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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Reversible, crash-retryable quarantine for retention-reserved local backup files. */
@Service
public class BackupQuarantineService {
    private static final String QUARANTINE_DIRECTORY = ".duno-quarantine";
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;
    private final String storageRoot;
    private final TransactionTemplate transactions;
    private final java.time.Duration integrityMaxAge;

    public BackupQuarantineService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
            UserDataScopeService dataScopes, @Value("${duno.backup.local-storage-root:}") String storageRoot,
            @Value("${duno.backup.quarantine-integrity-max-age:PT24H}") java.time.Duration integrityMaxAge,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
        this.storageRoot = storageRoot;
        this.integrityMaxAge = integrityMaxAge;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public QuarantineRecord quarantine(long artifactId, long evaluationId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (artifactId < 1) throw new IllegalArgumentException("备份记录 ID 无效");
        if (evaluationId < 1) throw new IllegalArgumentException("保留策略评估 ID 无效");
        if (storageRoot == null || storageRoot.isBlank()) throw new IllegalStateException("尚未配置 DUNO_BACKUP_LOCAL_STORAGE_ROOT");
        long actor = actorId();
        QuarantineRecord prepared = transactions.execute(status -> prepareQuarantine(artifactId, evaluationId, actor));
        if (prepared == null) throw new IllegalStateException("无法建立隔离任务");
        if ("QUARANTINED".equals(prepared.status())) return prepared;
        try {
            moveIntoQuarantine(prepared);
            return transactions.execute(status -> finishQuarantine(prepared.id(), actor));
        } catch (IOException | NoSuchAlgorithmException | RuntimeException failure) {
            recordFailure(prepared.id(), safeMessage(failure));
            throw new IllegalStateException("备份隔离尚未完成；待处理记录已保留，可安全重试", failure);
        }
    }

    public QuarantineRecord restore(long quarantineId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (quarantineId < 1) throw new IllegalArgumentException("隔离记录 ID 无效");
        long actor = actorId();
        QuarantineRecord prepared = transactions.execute(status -> prepareRestore(quarantineId));
        if (prepared == null) throw new IllegalStateException("无法准备隔离文件恢复");
        if ("RESTORED".equals(prepared.status())) return prepared;
        try {
            moveBackFromQuarantine(prepared);
            return transactions.execute(status -> finishRestore(prepared.id(), actor));
        } catch (IOException | NoSuchAlgorithmException | RuntimeException failure) {
            recordFailure(prepared.id(), safeMessage(failure));
            throw new IllegalStateException("隔离文件尚未恢复；恢复状态已保留，可安全重试", failure);
        }
    }

    public List<QuarantineRecord> list(int limit) {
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
            SELECT q.id, q.backup_artifact_id, q.retention_reservation_id, q.evaluation_id,
                   q.original_storage_reference, q.quarantine_relative_path, q.sha256, q.size_bytes,
                   q.status, q.initiated_by, q.initiated_at, q.completed_at, q.restored_by,
                   q.restored_at, q.last_error, q.integrity_status, q.last_integrity_check_at,
                   q.integrity_error
              FROM duno_backup_quarantine q
              JOIN duno_backup_artifact a ON a.id = q.backup_artifact_id
              JOIN duno_user owner ON owner.id = a.created_by
             WHERE (? = TRUE OR owner.id = ?
                    OR (? = TRUE AND owner.department_id = ?)
                    OR (? = TRUE AND owner.department_id IN (SELECT id FROM actor_department_tree)))
             ORDER BY q.id DESC LIMIT ?
            """, RECORD_MAPPER, scope.departmentId(), scope.all(), scope.actorId(),
                scope.department(), scope.departmentId(), scope.departmentTree(), limit);
    }


    /** Recomputes the quarantined file digest; never changes or removes the file. */
    public QuarantineRecord verifyIntegrity(long quarantineId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (quarantineId < 1) throw new IllegalArgumentException("隔离记录 ID 无效");
        return verifyIntegrityInternal(quarantineId, true);
    }

    /** Bounded, read-only file verification invoked by the scheduler. */
    public int verifyStaleQuarantinedFiles() {
        if (integrityMaxAge == null || integrityMaxAge.isNegative() || integrityMaxAge.isZero()) {
            throw new IllegalStateException("DUNO_BACKUP_QUARANTINE_INTEGRITY_MAX_AGE 配置必须为正值");
        }
        if (storageRoot == null || storageRoot.isBlank()) return 0;
        Instant cutoff = Instant.now().minus(integrityMaxAge);
        List<Long> ids = jdbc.query("""
            SELECT id FROM duno_backup_quarantine
             WHERE status = 'QUARANTINED'
               AND (last_integrity_check_at IS NULL OR last_integrity_check_at < ?)
             ORDER BY COALESCE(last_integrity_check_at, initiated_at), id
             LIMIT 100
            """, (rs, row) -> rs.getLong(1), java.sql.Timestamp.from(cutoff));
        int checked = 0;
        for (Long id : ids) {
            try {
                verifyIntegrityInternal(id, false);
                checked++;
            } catch (RuntimeException failure) {
                // One damaged/unavailable file must not block checks for other quarantined artifacts.
                System.getLogger(BackupQuarantineService.class.getName()).log(
                    System.Logger.Level.WARNING, "Quarantine integrity check failed for record " + id, failure);
            }
        }
        return checked;
    }

    private QuarantineRecord verifyIntegrityInternal(long quarantineId, boolean enforceActorScope) {
        QuarantineRecord record = findRecord(quarantineId);
        if (enforceActorScope) requireArtifactWithinCurrentScope(record.artifactId());
        if (!"QUARANTINED".equals(record.status())) {
            throw new IllegalStateException("只有已完成隔离的文件可以执行完整性巡检");
        }
        String result = "MATCH";
        String error = null;
        try {
            Path root = storageRootPath();
            Path file = resolveDestination(root, record.quarantineRelativePath());
            verifyDigest(file, record.sha256(), record.sizeBytes());
        } catch (NoSuchAlgorithmException unavailable) {
            result = "UNAVAILABLE";
            error = "SHA256_UNAVAILABLE";
        } catch (IOException unavailable) {
            result = "UNAVAILABLE";
            error = "FILESYSTEM_UNAVAILABLE";
        } catch (RuntimeException mismatch) {
            result = "MISMATCH";
            error = safeMessage(mismatch);
        }
        int updated = jdbc.update("""
            UPDATE duno_backup_quarantine
               SET integrity_status = ?, last_integrity_check_at = CURRENT_TIMESTAMP,
                   integrity_error = ?
             WHERE id = ? AND status = 'QUARANTINED'
            """, result, error, quarantineId);
        if (updated == 1 && !"MATCH".equals(result)) {
            jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('BACKUP_QUARANTINE_INTEGRITY_FAILED', ?, ?, jsonb_build_object(
                    'quarantineId', ?, 'backupArtifactId', ?, 'integrityStatus', ?, 'reason', ?))
                """, record.initiatedBy(), record.initiatedBy(), record.id(),
                    record.artifactId(), result, error);
        }
        return findRecord(quarantineId);
    }

    private QuarantineRecord prepareQuarantine(long artifactId, long evaluationId, long actor) {
        requireArtifactWithinCurrentScope(artifactId);
        QuarantineRecord existing = jdbc.query("""
            SELECT id, backup_artifact_id, retention_reservation_id, evaluation_id, original_storage_reference,
                   quarantine_relative_path, sha256, size_bytes, status, initiated_by, initiated_at,
                   completed_at, restored_by, restored_at, last_error,
                   integrity_status, last_integrity_check_at, integrity_error
              FROM duno_backup_quarantine
             WHERE backup_artifact_id = ? AND status IN ('PENDING', 'QUARANTINED', 'RESTORING')
             ORDER BY id DESC LIMIT 1 FOR UPDATE
            """, RECORD_MAPPER, artifactId).stream().findFirst().orElse(null);
        if (existing != null) {
            if (!Long.valueOf(evaluationId).equals(existing.evaluationId())) {
                throw new IllegalStateException("该备份已有隔离记录，且评估来源不一致");
            }
            if ("RESTORING".equals(existing.status())) {
                throw new IllegalStateException("隔离文件正在恢复，请使用文件恢复接口重试");
            }
            return existing;
        }
        Artifact artifact;
        try {
            artifact = jdbc.queryForObject("""
                SELECT a.storage_reference, a.sha256, a.size_bytes,
                       r.id AS reservation_id, r.evaluation_id
                  FROM duno_backup_artifact a
                  JOIN duno_backup_retention_reservation r
                    ON r.backup_artifact_id = a.id AND r.status = 'RESERVED'
                   AND r.evaluation_id = ?
                  JOIN duno_backup_retention_evaluation e
                    ON e.id = r.evaluation_id AND e.status = 'SUCCEEDED'
                   AND e.policy_version = (SELECT MAX(version) FROM duno_backup_retention_policy_version)
                   AND e.candidate_snapshot @> to_jsonb(a.id)
                 WHERE a.id = ? AND a.status = 'ATTESTED'
                   AND COALESCE((SELECT v.status FROM duno_backup_verification v
                                  WHERE v.backup_artifact_id = a.id ORDER BY v.id DESC LIMIT 1), '') = 'MATCH'
                   AND COALESCE((SELECT i.status FROM duno_backup_archive_inspection i
                                  WHERE i.backup_artifact_id = a.id ORDER BY i.id DESC LIMIT 1), '') = 'ARCHIVE_VALID'
                   AND NOT EXISTS (SELECT 1 FROM duno_backup_restore_execution x
                                    WHERE x.backup_artifact_id = a.id)
                 FOR UPDATE OF a, r
                """, (rs, row) -> new Artifact(rs.getString("storage_reference"),
                    rs.getString("sha256"), rs.getLong("size_bytes"), rs.getLong("reservation_id"),
                    rs.getLong("evaluation_id")), evaluationId, artifactId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalStateException("备份预留、成功评估、当前策略版本或最新完整性证据不匹配，拒绝隔离");
        }
        if (artifact.reference() == null || !artifact.reference().startsWith("local://")) {
            throw new IllegalArgumentException("隔离操作仅支持 local:// 本地备份文件");
        }
        try {
            Path root = storageRootPath();
            Path source = BackupArtifactVerificationService.resolveTarget(root,
                    artifact.reference().substring("local://".length()));
            verifyDigest(source, artifact.sha256(), artifact.sizeBytes());
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("无法验证原始备份文件，拒绝建立隔离任务", failure);
        }
        String relative = QUARANTINE_DIRECTORY + "/" + UUID.randomUUID() + ".dump";
        return jdbc.queryForObject("""
            INSERT INTO duno_backup_quarantine
                (backup_artifact_id, retention_reservation_id, evaluation_id, original_storage_reference,
                 quarantine_relative_path, sha256, size_bytes, status, initiated_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING', ?)
            RETURNING id, backup_artifact_id, retention_reservation_id, evaluation_id, original_storage_reference,
                      quarantine_relative_path, sha256, size_bytes, status, initiated_by, initiated_at,
                      completed_at, restored_by, restored_at, last_error,
                      integrity_status, last_integrity_check_at, integrity_error
            """, RECORD_MAPPER, artifactId, artifact.reservationId(), artifact.evaluationId(),
                artifact.reference(), relative, artifact.sha256(), artifact.sizeBytes(), actor);
    }

    private void moveIntoQuarantine(QuarantineRecord record) throws IOException, NoSuchAlgorithmException {
        Path root = storageRootPath();
        Path source = resolveDestination(root,
                record.originalStorageReference().substring("local://".length()));
        Path directory = root.resolve(QUARANTINE_DIRECTORY);
        Files.createDirectories(directory);
        Path realDirectory = directory.toRealPath();
        if (!realDirectory.startsWith(root) || Files.isSymbolicLink(directory)) {
            throw new IllegalStateException("隔离目录不安全或超出备份存储根目录");
        }
        Path target = resolveDestination(root, record.quarantineRelativePath());
        boolean sourceExists = Files.exists(source, LinkOption.NOFOLLOW_LINKS);
        boolean targetExists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        if (sourceExists && targetExists) throw new IllegalStateException("原始文件和隔离文件同时存在，拒绝覆盖");
        if (sourceExists) {
            verifyDigest(source, record.sha256(), record.sizeBytes());
            atomicMove(source, target, "隔离");
        } else if (!targetExists) {
            throw new IllegalStateException("原始备份文件和隔离目标均不存在");
        }
        verifyDigest(target, record.sha256(), record.sizeBytes());
    }

    private QuarantineRecord finishQuarantine(long id, long actor) {
        int updated = jdbc.update("""
            UPDATE duno_backup_quarantine
               SET status = 'QUARANTINED', completed_at = CURRENT_TIMESTAMP, last_error = NULL
             WHERE id = ? AND status = 'PENDING'
            """, id);
        QuarantineRecord record = findRecord(id);
        if (updated == 0 && !"QUARANTINED".equals(record.status())) {
            throw new IllegalStateException("隔离记录状态已变化，拒绝覆盖");
        }
        if (updated == 1) audit(actor, record, "BACKUP_ARTIFACT_QUARANTINED");
        return record;
    }

    private QuarantineRecord prepareRestore(long id) {
        QuarantineRecord current = findRecordForUpdate(id);
        requireArtifactWithinCurrentScope(current.artifactId());
        if ("RESTORED".equals(current.status())) return current;
        if (!"QUARANTINED".equals(current.status()) && !"RESTORING".equals(current.status())) {
            throw new IllegalStateException("只有已完成隔离的备份文件可以恢复");
        }
        if ("QUARANTINED".equals(current.status())) {
            Boolean approvedDeletion = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_request
                                WHERE quarantine_id = ? AND status = 'APPROVED')
                """, Boolean.class, id);
            if (Boolean.TRUE.equals(approvedDeletion)) {
                throw new IllegalStateException("隔离文件已有独立审批通过的物理删除申请，禁止恢复");
            }
            int updated = jdbc.update("""
                UPDATE duno_backup_quarantine SET status = 'RESTORING', last_error = NULL
                 WHERE id = ? AND status = 'QUARANTINED'
                """, id);
            if (updated != 1) throw new IllegalStateException("隔离状态已变化，请重新读取");
        }
        return findRecord(id);
    }

    private void moveBackFromQuarantine(QuarantineRecord record) throws IOException, NoSuchAlgorithmException {
        Path root = storageRootPath();
        Files.createDirectories(root.resolve(QUARANTINE_DIRECTORY));
        Path original = resolveDestination(root,
                record.originalStorageReference().substring("local://".length()));
        Path quarantined = resolveDestination(root, record.quarantineRelativePath());
        boolean originalExists = Files.exists(original, LinkOption.NOFOLLOW_LINKS);
        boolean quarantineExists = Files.exists(quarantined, LinkOption.NOFOLLOW_LINKS);
        if (originalExists && quarantineExists) throw new IllegalStateException("原始路径和隔离路径同时存在，拒绝覆盖");
        if (quarantineExists) {
            verifyDigest(quarantined, record.sha256(), record.sizeBytes());
            atomicMove(quarantined, original, "恢复");
        } else if (!originalExists) {
            throw new IllegalStateException("隔离文件和原始文件均不存在");
        }
        verifyDigest(original, record.sha256(), record.sizeBytes());
    }

    private QuarantineRecord finishRestore(long id, long actor) {
        QuarantineRecord record = findRecordForUpdate(id);
        if ("RESTORED".equals(record.status())) return record;
        int updated = jdbc.update("""
            UPDATE duno_backup_quarantine
               SET status = 'RESTORED', restored_by = ?, restored_at = CURRENT_TIMESTAMP,
                   last_error = NULL
             WHERE id = ? AND status = 'RESTORING'
            """, actor, id);
        if (updated != 1) throw new IllegalStateException("隔离恢复状态已变化，拒绝报告成功");
        int released = jdbc.update("""
            UPDATE duno_backup_retention_reservation
               SET status = 'RELEASED', released_by = ?, released_at = CURRENT_TIMESTAMP
             WHERE id = ? AND status = 'RESERVED'
            """, actor, record.reservationId());
        if (released != 1) throw new IllegalStateException("文件已恢复，但清理预留释放失败，需要人工核查");
        audit(actor, record, "BACKUP_ARTIFACT_QUARANTINE_RESTORED");
        jdbc.update("""
            INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
            VALUES ('BACKUP_RETENTION_RESERVATION_RELEASED', ?, ?, jsonb_build_object(
                'backupArtifactId', ?, 'reservationId', ?, 'reason', 'QUARANTINE_FILE_RESTORED'))
            """, actor, actor, record.artifactId(), record.reservationId());
        return findRecord(id);
    }

    private void recordFailure(long id, String message) {
        jdbc.update("""
            UPDATE duno_backup_quarantine SET last_error = ?
             WHERE id = ? AND status IN ('PENDING', 'RESTORING')
            """, message, id);
    }

    private QuarantineRecord findRecord(long id) {
        try {
            return jdbc.queryForObject("""
                SELECT id, backup_artifact_id, retention_reservation_id, evaluation_id, original_storage_reference,
                       quarantine_relative_path, sha256, size_bytes, status, initiated_by, initiated_at,
                       completed_at, restored_by, restored_at, last_error,
                   integrity_status, last_integrity_check_at, integrity_error
                  FROM duno_backup_quarantine WHERE id = ?
                """, RECORD_MAPPER, id);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("隔离记录不存在");
        }
    }

    private QuarantineRecord findRecordForUpdate(long id) {
        try {
            return jdbc.queryForObject("""
                SELECT id, backup_artifact_id, retention_reservation_id, evaluation_id, original_storage_reference,
                       quarantine_relative_path, sha256, size_bytes, status, initiated_by, initiated_at,
                       completed_at, restored_by, restored_at, last_error,
                   integrity_status, last_integrity_check_at, integrity_error
                  FROM duno_backup_quarantine WHERE id = ? FOR UPDATE
                """, RECORD_MAPPER, id);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("隔离记录不存在");
        }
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

    private Path storageRootPath() throws IOException {
        if (storageRoot == null || storageRoot.isBlank()) throw new IllegalStateException("尚未配置本地备份存储根目录");
        return Path.of(storageRoot).toRealPath();
    }

    private static Path resolveDestination(Path root, String relativeReference) throws IOException {
        if (relativeReference == null || relativeReference.isBlank()) throw new IllegalArgumentException("存储路径不能为空");
        Path relative = Path.of(relativeReference);
        if (relative.isAbsolute() || relativeReference.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("存储路径必须是根目录内的相对路径");
        }
        Path candidate = root.resolve(relative).normalize();
        if (!candidate.startsWith(root) || candidate.getParent() == null) {
            throw new IllegalArgumentException("存储路径不能越过配置根目录");
        }
        Path parent = candidate.getParent();
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(parent)) {
            throw new IllegalStateException("目标目录不存在或不是安全目录");
        }
        Path realParent = parent.toRealPath();
        if (!realParent.startsWith(root)) throw new IllegalArgumentException("目标目录超出备份存储根目录");
        return realParent.resolve(candidate.getFileName()).normalize();
    }

    private static void atomicMove(Path source, Path target, String operation) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            throw new IllegalStateException("存储文件系统不支持原子" + operation + "移动，已拒绝非原子操作", unsupported);
        }
    }

    private static void verifyDigest(Path file, String sha256, long sizeBytes)
            throws IOException, NoSuchAlgorithmException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) {
            throw new IllegalStateException("备份文件不是安全的普通文件");
        }
        BackupArtifactVerificationService.FileDigest digest = BackupArtifactVerificationService.digest(file);
        if (digest.sizeBytes() != sizeBytes || !digest.sha256().equalsIgnoreCase(sha256)) {
            throw new IllegalStateException("备份文件 SHA-256 或大小与见证清单不一致");
        }
    }

    private void audit(long actor, QuarantineRecord record, String event) {
        jdbc.update("""
            INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
            VALUES (?, ?, ?, jsonb_build_object('backupArtifactId', ?, 'quarantineId', ?,
                'retentionReservationId', ?, 'evaluationId', ?, 'sha256', ?, 'sizeBytes', ?, 'status', ?))
            """, event, actor, actor, record.artifactId(), record.id(), record.reservationId(), record.evaluationId(),
                record.sha256(), record.sizeBytes(), record.status());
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

    private static String safeMessage(Throwable failure) {
        if (failure instanceof AtomicMoveNotSupportedException) return "ATOMIC_MOVE_UNSUPPORTED";
        if (failure instanceof NoSuchAlgorithmException) return "SHA256_UNAVAILABLE";
        if (failure instanceof IOException) return "FILESYSTEM_OPERATION_FAILED";
        if (failure instanceof IllegalStateException || failure instanceof IllegalArgumentException) {
            String message = failure.getMessage();
            if (message != null && !message.isBlank()) return message.length() > 900 ? message.substring(0, 900) : message;
        }
        return "QUARANTINE_OPERATION_FAILED";
    }

    private static final RowMapper<QuarantineRecord> RECORD_MAPPER = (rs, row) ->
        new QuarantineRecord(rs.getLong("id"), rs.getLong("backup_artifact_id"),
            rs.getLong("retention_reservation_id"), nullableLong(rs, "evaluation_id"), rs.getString("original_storage_reference"),
            rs.getString("quarantine_relative_path"), rs.getString("sha256"), rs.getLong("size_bytes"),
            rs.getString("status"), rs.getLong("initiated_by"), rs.getTimestamp("initiated_at").toInstant(),
            rs.getTimestamp("completed_at") == null ? null : rs.getTimestamp("completed_at").toInstant(),
            nullableLong(rs, "restored_by"),
            rs.getTimestamp("restored_at") == null ? null : rs.getTimestamp("restored_at").toInstant(),
            rs.getString("last_error"), rs.getString("integrity_status"),
            rs.getTimestamp("last_integrity_check_at") == null ? null : rs.getTimestamp("last_integrity_check_at").toInstant(),
            rs.getString("integrity_error"));

    private static Long nullableLong(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private record Artifact(String reference, String sha256, long sizeBytes, long reservationId, long evaluationId) { }

    public record QuarantineRecord(long id, long artifactId, long reservationId, Long evaluationId,
            String originalStorageReference, String quarantineRelativePath, String sha256,
            long sizeBytes, String status, long initiatedBy, Instant initiatedAt,
            Instant completedAt, Long restoredBy, Instant restoredAt, String lastError,
            String integrityStatus, Instant lastIntegrityCheckAt, String integrityError) { }
}
