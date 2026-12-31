package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Value;
import java.nio.file.Path;
import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Append-only, independent human disposition for failed physical deletion attempts.
 * Retry is limited to interrupted or filesystem-delete failures with PRESENT_MATCH evidence.
 */
@Service
public class BackupQuarantineDeletionReviewService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;
    private final String storageRoot;

    public BackupQuarantineDeletionReviewService(
            JdbcTemplate jdbc, PermissionAuthorizationService authorization, UserDataScopeService dataScopes,
            @Value("${duno.backup.local-storage-root:}") String storageRoot) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
        this.storageRoot = storageRoot;
    }

    @Transactional
    public Review review(long executionId, String disposition, String reason) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (executionId < 1) throw new IllegalArgumentException("删除执行 ID 无效");
        String decision = disposition == null ? "" : disposition.trim().toUpperCase(Locale.ROOT);
        String note = reason == null ? "" : reason.trim();
        validateDecision(decision, note);
        // Share the execution lock with the deletion worker so a reviewed restore cannot race a delete.
        jdbc.queryForObject("""
            SELECT pg_advisory_xact_lock((1146441807::bigint << 32) | (?::bigint & 4294967295))
            """, Object.class, executionId);
        long actor = actorId();
        ReviewTarget target;
        try {
            target = jdbc.queryForObject("""
                SELECT e.id, e.deletion_request_id, e.quarantine_id, e.backup_artifact_id, e.executed_by, e.recovery_assessment,
                       r.requested_by, r.approved_by, e.error_code, e.status,
                       q.quarantine_relative_path, e.verified_sha256, e.verified_size_bytes,
                       e.recovery_observed_sha256, e.recovery_observed_size_bytes
                  FROM duno_backup_quarantine_deletion_execution e
                  JOIN duno_backup_quarantine_deletion_request r ON r.id = e.deletion_request_id
                  JOIN duno_backup_quarantine q ON q.id = e.quarantine_id
                 WHERE e.id = ?
                """, (rs, row) -> new ReviewTarget(rs.getLong("id"), rs.getLong("deletion_request_id"), rs.getLong("quarantine_id"),
                    rs.getLong("backup_artifact_id"), rs.getLong("executed_by"), rs.getString("recovery_assessment"),
                    rs.getLong("requested_by"), rs.getLong("approved_by"),
                    rs.getString("error_code"), rs.getString("status"),
                    rs.getString("quarantine_relative_path"), rs.getString("verified_sha256"),
                    rs.getLong("verified_size_bytes"), rs.getString("recovery_observed_sha256"),
                    nullableLong(rs, "recovery_observed_size_bytes")), executionId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("删除执行记录不存在");
        }
        requireArtifactWithinCurrentScope(target.artifactId());
        if (!"FAILED".equals(target.status()) || !isReviewableError(target.errorCode())) {
            throw new IllegalStateException("只有可核查的失败删除执行记录可以进入人工核查");
        }
        validateEvidenceDisposition(decision, target.assessment());
        validateIndependentReviewer(actor, target.executedBy(), target.requestedBy(), target.approvedBy());
        if ("RETRY_APPROVED".equals(decision)
                && !isRetryEligible(target.errorCode(), target.assessment())) {
            throw new IllegalStateException("仅中断或文件系统删除失败且文件摘要、大小均匹配时才允许批准重试");
        }
        if (restoresQuarantineAfterReview(decision)) {
            if (!"EXECUTION_INTERRUPTED".equals(target.errorCode())
                    || !"STAGED_MATCH".equals(target.assessment())
                    || target.observedSha256() == null
                    || !target.expectedSha256().equalsIgnoreCase(target.observedSha256())
                    || target.observedSizeBytes() == null
                    || target.expectedSizeBytes() != target.observedSizeBytes()) {
                throw new IllegalStateException("只有摘要和大小均匹配的中断暂存文件才允许恢复原位");
            }
            if (storageRoot == null || storageRoot.isBlank()) {
                throw new IllegalStateException("未配置隔离文件存储根目录，拒绝恢复暂存文件");
            }
            try {
                new BackupQuarantineFileStager(Path.of(storageRoot)).restore(
                        executionId, target.relativePath(), target.expectedSha256(), target.expectedSizeBytes());
            } catch (IOException | NoSuchAlgorithmException failure) {
                throw new IllegalStateException("暂存文件恢复失败；原文件与暂存证据均予以保留", failure);
            }
        }
        try {
            Review saved = jdbc.queryForObject("""
                INSERT INTO duno_backup_quarantine_deletion_review
                    (deletion_execution_id, quarantine_id, disposition, reason, reviewed_by)
                VALUES (?, ?, ?, ?, ?)
                RETURNING id, deletion_execution_id, quarantine_id, disposition, reason, reviewed_by, reviewed_at
                """, MAPPER, executionId, target.quarantineId(), decision, note, actor);
            if (restoresQuarantineAfterReview(decision)) {
                int quarantine = jdbc.update("""
                    UPDATE duno_backup_quarantine
                       SET status = 'QUARANTINED', integrity_status = 'MATCH', integrity_error = NULL,
                           last_integrity_check_at = CURRENT_TIMESTAMP, last_error = NULL
                     WHERE id = ? AND status = 'DELETE_FAILED'
                    """, target.quarantineId());
                if (quarantine != 1) {
                    throw new IllegalStateException("隔离状态无法安全恢复；事务已回滚，请重新核查");
                }
                int request = jdbc.update("""
                    UPDATE duno_backup_quarantine_deletion_request
                       SET status = 'CANCELLED', cancelled_by = ?, cancelled_at = CURRENT_TIMESTAMP
                     WHERE id = ? AND status = 'APPROVED'
                    """, actor, target.deletionRequestId());
                if (request != 1) {
                    throw new IllegalStateException("删除申请无法安全撤销；事务已回滚，请重新核查");
                }
            }
            jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('BACKUP_QUARANTINE_DELETION_MANUALLY_REVIEWED', ?, ?, jsonb_build_object(
                    'deletionExecutionId', ?, 'deletionRequestId', ?, 'quarantineId', ?, 'disposition', ?,
                    'recoveryAssessment', CAST(? AS VARCHAR), 'reason', ?))
                """, actor, actor, executionId, target.deletionRequestId(), target.quarantineId(),
                    decision, target.assessment(), note);
            return saved;
        } catch (DuplicateKeyException duplicate) {
            throw new IllegalStateException("该删除执行记录已经完成过人工核查，核查记录不可覆盖", duplicate);
        }
    }

    @Transactional(readOnly = true)
    public List<Review> list(int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        UserDataScopeService.UserScope scope = requireCurrentScope();
        return jdbc.query("""
            WITH RECURSIVE actor_department_tree(id) AS (
                SELECT id FROM duno_department WHERE id = ?
                UNION
                SELECT child.id FROM duno_department child
                  JOIN actor_department_tree parent ON child.parent_id = parent.id
                 WHERE child.status = 'ACTIVE'
            )
            SELECT r.id, r.deletion_execution_id, r.quarantine_id, r.disposition, r.reason,
                   r.reviewed_by, r.reviewed_at
              FROM duno_backup_quarantine_deletion_review r
              JOIN duno_backup_quarantine_deletion_execution e ON e.id = r.deletion_execution_id
              JOIN duno_backup_artifact a ON a.id = e.backup_artifact_id
              JOIN duno_user owner ON owner.id = a.created_by
             WHERE (? = TRUE OR owner.id = ?
                    OR (? = TRUE AND owner.department_id = ?)
                    OR (? = TRUE AND owner.department_id IN (SELECT id FROM actor_department_tree)))
             ORDER BY r.id DESC LIMIT ?
            """, MAPPER, scope.departmentId(), scope.all(), scope.actorId(),
                scope.department(), scope.departmentId(), scope.departmentTree(), limit);
    }


    @Transactional(readOnly = true)
    public List<PendingReview> pending(int limit, String assessment) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        String filter = validateAssessmentFilter(assessment);
        UserDataScopeService.UserScope scope = requireCurrentScope();
        return jdbc.query("""
            WITH RECURSIVE actor_department_tree(id) AS (
                SELECT id FROM duno_department WHERE id = ?
                UNION
                SELECT child.id FROM duno_department child
                  JOIN actor_department_tree parent ON child.parent_id = parent.id
                 WHERE child.status = 'ACTIVE'
            )
            SELECT e.id, e.deletion_request_id, e.quarantine_id, e.backup_artifact_id,
                   e.error_code, e.recovery_assessment, e.recovery_checked_at, e.verified_sha256,
                   e.verified_size_bytes, e.recovery_observed_sha256, e.recovery_observed_size_bytes
              FROM duno_backup_quarantine_deletion_execution e
              JOIN duno_backup_artifact a ON a.id = e.backup_artifact_id
              JOIN duno_user owner ON owner.id = a.created_by
              LEFT JOIN duno_backup_quarantine_deletion_review r ON r.deletion_execution_id = e.id
             WHERE (? = TRUE OR owner.id = ?
                    OR (? = TRUE AND owner.department_id = ?)
                    OR (? = TRUE AND owner.department_id IN (SELECT id FROM actor_department_tree)))
               AND e.status = 'FAILED'
               AND e.error_code IN ('EXECUTION_INTERRUPTED', 'FILESYSTEM_DELETE_FAILED',
                   'DELETE_VALIDATION_FAILED', 'DIGEST_MISMATCH', 'SIZE_MISMATCH',
                   'FILE_MISSING_OR_UNSAFE', 'SHA256_UNAVAILABLE')
               AND r.id IS NULL
               AND (CAST(? AS VARCHAR) IS NULL
                    OR (CAST(? AS VARCHAR) = 'UNCLASSIFIED' AND (e.recovery_assessment IS NULL OR e.recovery_assessment NOT IN
                        ('PRESENT_MATCH', 'PRESENT_MISMATCH', 'STAGED_MATCH', 'STAGED_MISMATCH',
                         'AMBIGUOUS_COPIES', 'MISSING', 'UNSAFE_PATH', 'UNAVAILABLE')))
                    OR e.recovery_assessment = ?)
             ORDER BY e.recovery_checked_at ASC NULLS FIRST, e.id ASC
             LIMIT ?
            """, (rs, row) -> {
                String errorCode = rs.getString("error_code");
                String evidence = rs.getString("recovery_assessment");
                return new PendingReview(rs.getLong("id"), rs.getLong("deletion_request_id"),
                    rs.getLong("quarantine_id"), rs.getLong("backup_artifact_id"), errorCode, evidence,
                    rs.getTimestamp("recovery_checked_at") == null ? null
                            : rs.getTimestamp("recovery_checked_at").toInstant(), rs.getString("verified_sha256"),
                    rs.getLong("verified_size_bytes"), rs.getString("recovery_observed_sha256"),
                    nullableLong(rs, "recovery_observed_size_bytes"), isRetryEligible(errorCode, evidence),
                    recommendedAction(errorCode, evidence));
            }, scope.departmentId(), scope.all(), scope.actorId(), scope.department(),
                scope.departmentId(), scope.departmentTree(), filter, filter, filter, limit);
    }

    @Transactional(readOnly = true)
    public ReviewQueueSummary pendingSummary() {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        UserDataScopeService.UserScope scope = requireCurrentScope();
        return jdbc.queryForObject("""
            WITH RECURSIVE actor_department_tree(id) AS (
                SELECT id FROM duno_department WHERE id = ?
                UNION
                SELECT child.id FROM duno_department child
                  JOIN actor_department_tree parent ON child.parent_id = parent.id
                 WHERE child.status = 'ACTIVE'
            )
            SELECT COUNT(*) AS total_pending,
                   COUNT(*) FILTER (WHERE e.recovery_assessment = 'PRESENT_MATCH') AS present_match,
                   COUNT(*) FILTER (WHERE e.recovery_assessment = 'PRESENT_MISMATCH') AS present_mismatch,
                   COUNT(*) FILTER (WHERE e.recovery_assessment = 'STAGED_MATCH') AS staged_match,
                   COUNT(*) FILTER (WHERE e.recovery_assessment = 'STAGED_MISMATCH') AS staged_mismatch,
                   COUNT(*) FILTER (WHERE e.recovery_assessment = 'AMBIGUOUS_COPIES') AS ambiguous_copies,
                   COUNT(*) FILTER (WHERE e.recovery_assessment = 'MISSING') AS missing,
                   COUNT(*) FILTER (WHERE e.recovery_assessment = 'UNSAFE_PATH') AS unsafe_path,
                   COUNT(*) FILTER (WHERE e.recovery_assessment = 'UNAVAILABLE') AS unavailable,
                   COUNT(*) FILTER (WHERE e.recovery_assessment IS NULL OR e.recovery_assessment NOT IN
                       ('PRESENT_MATCH', 'PRESENT_MISMATCH', 'STAGED_MATCH', 'STAGED_MISMATCH',
                        'AMBIGUOUS_COPIES', 'MISSING', 'UNSAFE_PATH', 'UNAVAILABLE')) AS unclassified
              FROM duno_backup_quarantine_deletion_execution e
              JOIN duno_backup_artifact a ON a.id = e.backup_artifact_id
              JOIN duno_user owner ON owner.id = a.created_by
              LEFT JOIN duno_backup_quarantine_deletion_review r ON r.deletion_execution_id = e.id
             WHERE (? = TRUE OR owner.id = ?
                    OR (? = TRUE AND owner.department_id = ?)
                    OR (? = TRUE AND owner.department_id IN (SELECT id FROM actor_department_tree)))
               AND e.status = 'FAILED'
               AND e.error_code IN ('EXECUTION_INTERRUPTED', 'FILESYSTEM_DELETE_FAILED',
                   'DELETE_VALIDATION_FAILED', 'DIGEST_MISMATCH', 'SIZE_MISMATCH',
                   'FILE_MISSING_OR_UNSAFE', 'SHA256_UNAVAILABLE')
               AND r.id IS NULL
            """, (rs, row) -> new ReviewQueueSummary(rs.getLong("total_pending"),
                rs.getLong("present_match"), rs.getLong("present_mismatch"),
                rs.getLong("staged_match"), rs.getLong("staged_mismatch"), rs.getLong("ambiguous_copies"), rs.getLong("missing"),
                rs.getLong("unsafe_path"), rs.getLong("unavailable"), rs.getLong("unclassified")),
                scope.departmentId(), scope.all(), scope.actorId(), scope.department(),
                scope.departmentId(), scope.departmentTree());
    }

    static String validateAssessmentFilter(String assessment) {
        if (assessment == null || assessment.isBlank()) return null;
        String value = assessment.trim().toUpperCase(Locale.ROOT);
        if (!List.of("PRESENT_MATCH", "PRESENT_MISMATCH", "STAGED_MATCH", "STAGED_MISMATCH",
                "AMBIGUOUS_COPIES", "MISSING", "UNSAFE_PATH", "UNAVAILABLE", "UNCLASSIFIED")
                .contains(value)) {
            throw new IllegalArgumentException("不支持的文件恢复证据分类");
        }
        return value;
    }

    static void validateEvidenceDisposition(String disposition, String assessment) {
        if (assessment == null && !"ESCALATED".equals(disposition)) {
            throw new IllegalStateException("历史记录缺少文件取证时仅允许记录 ESCALATED，不允许重试或恢复");
        }
    }

    static boolean isReviewableError(String errorCode) {
        return List.of("EXECUTION_INTERRUPTED", "FILESYSTEM_DELETE_FAILED", "DELETE_VALIDATION_FAILED",
                "DIGEST_MISMATCH", "SIZE_MISMATCH", "FILE_MISSING_OR_UNSAFE", "SHA256_UNAVAILABLE")
                .contains(errorCode);
    }

    static boolean restoresQuarantineAfterReview(String disposition) {
        return "RESTORE_STAGED".equals(disposition);
    }

    static boolean isRetryEligible(String assessment) {
        return "PRESENT_MATCH".equals(assessment);
    }

    static boolean isRetryEligible(String errorCode, String assessment) {
        return "PRESENT_MATCH".equals(assessment)
                && List.of("EXECUTION_INTERRUPTED", "FILESYSTEM_DELETE_FAILED").contains(errorCode);
    }

    static String recommendedAction(String assessment) {
        return recommendedAction("EXECUTION_INTERRUPTED", assessment);
    }

    static String recommendedAction(String errorCode, String assessment) {
        if ("PRESENT_MATCH".equals(assessment) && !isRetryEligible(errorCode, assessment)) {
            return "文件与原始清单匹配，但失败类型不允许自动重试；保持隔离并升级人工调查。";
        }
        return switch (assessment == null ? "" : assessment) {
            case "PRESENT_MATCH" -> "核对原始清单与现场文件；由独立审核人批准后才可重新执行，执行时仍会重新校验。";
            case "STAGED_MATCH" -> "暂存文件与原始清单匹配；由独立审核人提交 RESTORE_STAGED 后原子恢复到隔离目录。";
            case "STAGED_MISMATCH" -> "暂存文件与原始清单不匹配；禁止恢复或删除，保全证据并升级存储管理员。";
            case "AMBIGUOUS_COPIES" -> "原隔离路径与暂存路径同时存在文件；禁止恢复、重试或删除，保全两份证据并升级存储管理员。";
            case "PRESENT_MISMATCH" -> "禁止重试删除；保全文件与摘要证据，调查文件变更来源并升级存储管理员。";
            case "MISSING" -> "禁止将缺失视为删除成功；核对挂载、目录和存储快照，升级人工调查。";
            case "UNSAFE_PATH" -> "禁止访问或删除该路径；检查符号链接、目录权限与路径边界，升级安全调查。";
            case "UNAVAILABLE" -> "存储证据不可用；禁止直接重试，先恢复只读检查能力，再由人工重新评估。";
            default -> "证据分类未知；保持失败状态并升级人工调查。";
        };
    }

    private static Long nullableLong(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    static void validateIndependentReviewer(long reviewer, long executor, long requester, long approver) {
        if (reviewer < 1 || reviewer == executor || reviewer == requester || reviewer == approver) {
            throw new IllegalStateException("人工核查人必须独立于执行人、申请人和审批人");
        }
    }

    static void validateDecision(String disposition, String reason) {
        if (!List.of("RETRY_APPROVED", "ESCALATED", "RESTORE_STAGED").contains(disposition)) {
            throw new IllegalArgumentException("人工核查结论仅支持 RETRY_APPROVED、ESCALATED 或 RESTORE_STAGED");
        }
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw new IllegalArgumentException("人工核查原因必须为1到500个字符");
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
                "SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'", Long.class, auth.getName());
            if (id == null) throw new IdentityAccessDeniedException("当前操作者账户不可用");
            return id;
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("当前操作者账户不可用");
        }
    }

    private UserDataScopeService.UserScope requireCurrentScope() {
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        if (scope == null) throw new IdentityAccessDeniedException("无法解析当前账户数据范围，已拒绝访问");
        return scope;
    }

    private void requireArtifactWithinCurrentScope(long artifactId) {
        Long creatorId;
        try {
            creatorId = jdbc.queryForObject(
                    "SELECT created_by FROM duno_backup_artifact WHERE id = ?", Long.class, artifactId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("备份记录不在当前账户的数据范围内");
        }
        if (creatorId == null) throw new IdentityAccessDeniedException("备份记录缺少有效创建者，已拒绝访问");
        dataScopes.requireUserWithinCurrentScope(creatorId);
    }

    private static final org.springframework.jdbc.core.RowMapper<Review> MAPPER = (rs, row) ->
        new Review(rs.getLong("id"), rs.getLong("deletion_execution_id"), rs.getLong("quarantine_id"),
            rs.getString("disposition"), rs.getString("reason"), rs.getLong("reviewed_by"),
            rs.getTimestamp("reviewed_at").toInstant());

    private record ReviewTarget(long id, long deletionRequestId, long quarantineId, long artifactId,
            long executedBy, String assessment,
            long requestedBy, long approvedBy, String errorCode, String status, String relativePath,
            String expectedSha256, long expectedSizeBytes, String observedSha256, Long observedSizeBytes) { }

    public record Review(long id, long executionId, long quarantineId, String disposition,
            String reason, long reviewedBy, Instant reviewedAt) { }

    public record PendingReview(long executionId, long deletionRequestId, long quarantineId,
            long artifactId, String errorCode, String recoveryAssessment, Instant checkedAt, String expectedSha256,
            long expectedSizeBytes, String observedSha256, Long observedSizeBytes,
            boolean retryEligible, String recommendedAction) { }

    public record ReviewQueueSummary(long totalPending, long presentMatch, long presentMismatch,
            long stagedMatch, long stagedMismatch, long ambiguousCopies, long missing, long unsafePath,
            long unavailable, long unclassified) { }
}
