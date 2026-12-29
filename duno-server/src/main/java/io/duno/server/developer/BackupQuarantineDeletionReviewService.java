package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.dao.DuplicateKeyException;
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
 * Append-only, independent human disposition for interrupted physical deletion.
 * Only a PRESENT_MATCH assessment may authorize a retry.
 */
@Service
public class BackupQuarantineDeletionReviewService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;

    public BackupQuarantineDeletionReviewService(
            JdbcTemplate jdbc, PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    @Transactional
    public Review review(long executionId, String disposition, String reason) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (executionId < 1) throw new IllegalArgumentException("删除执行 ID 无效");
        String decision = disposition == null ? "" : disposition.trim().toUpperCase(Locale.ROOT);
        String note = reason == null ? "" : reason.trim();
        validateDecision(decision, note);
        long actor = actorId();
        ReviewTarget target;
        try {
            target = jdbc.queryForObject("""
                SELECT e.id, e.quarantine_id, e.executed_by, e.recovery_assessment,
                       r.requested_by, r.approved_by, e.error_code, e.status
                  FROM duno_backup_quarantine_deletion_execution e
                  JOIN duno_backup_quarantine_deletion_request r ON r.id = e.deletion_request_id
                 WHERE e.id = ?
                """, (rs, row) -> new ReviewTarget(rs.getLong("id"), rs.getLong("quarantine_id"),
                    rs.getLong("executed_by"), rs.getString("recovery_assessment"),
                    rs.getLong("requested_by"), rs.getLong("approved_by"),
                    rs.getString("error_code"), rs.getString("status")), executionId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("删除执行记录不存在");
        }
        if (!"FAILED".equals(target.status()) || !"EXECUTION_INTERRUPTED".equals(target.errorCode())
                || target.assessment() == null) {
            throw new IllegalStateException("只有已完成中断取证的失败执行记录可以进入人工核查");
        }
        if (actor == target.executedBy() || actor == target.requestedBy() || actor == target.approvedBy()) {
            throw new IllegalStateException("人工核查人必须独立于执行人、申请人和审批人");
        }
        if ("RETRY_APPROVED".equals(decision) && !"PRESENT_MATCH".equals(target.assessment())) {
            throw new IllegalStateException("只有文件存在且 SHA-256 与大小均匹配时才允许批准重试");
        }
        try {
            Review saved = jdbc.queryForObject("""
                INSERT INTO duno_backup_quarantine_deletion_review
                    (deletion_execution_id, quarantine_id, disposition, reason, reviewed_by)
                VALUES (?, ?, ?, ?, ?)
                RETURNING id, deletion_execution_id, quarantine_id, disposition, reason, reviewed_by, reviewed_at
                """, MAPPER, executionId, target.quarantineId(), decision, note, actor);
            jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('BACKUP_QUARANTINE_DELETION_MANUALLY_REVIEWED', ?, ?, jsonb_build_object(
                    'deletionExecutionId', ?, 'quarantineId', ?, 'disposition', ?,
                    'recoveryAssessment', ?, 'reason', ?))
                """, actor, actor, executionId, target.quarantineId(), decision, target.assessment(), note);
            return saved;
        } catch (DuplicateKeyException duplicate) {
            throw new IllegalStateException("该删除执行记录已经完成过人工核查，核查记录不可覆盖", duplicate);
        }
    }

    @Transactional(readOnly = true)
    public List<Review> list(int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        return jdbc.query("""
            SELECT id, deletion_execution_id, quarantine_id, disposition, reason, reviewed_by, reviewed_at
              FROM duno_backup_quarantine_deletion_review
             ORDER BY id DESC LIMIT ?
            """, MAPPER, limit);
    }

    static void validateDecision(String disposition, String reason) {
        if (!"RETRY_APPROVED".equals(disposition) && !"ESCALATED".equals(disposition)) {
            throw new IllegalArgumentException("人工核查结论仅支持 RETRY_APPROVED 或 ESCALATED");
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

    private static final org.springframework.jdbc.core.RowMapper<Review> MAPPER = (rs, row) ->
        new Review(rs.getLong("id"), rs.getLong("deletion_execution_id"), rs.getLong("quarantine_id"),
            rs.getString("disposition"), rs.getString("reason"), rs.getLong("reviewed_by"),
            rs.getTimestamp("reviewed_at").toInstant());

    private record ReviewTarget(long id, long quarantineId, long executedBy, String assessment,
            long requestedBy, long approvedBy, String errorCode, String status) { }

    public record Review(long id, long executionId, long quarantineId, String disposition,
            String reason, long reviewedBy, Instant reviewedAt) { }
}
