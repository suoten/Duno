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

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Two-person approval gate for eventual physical deletion.
 * This service never deletes files; it only records a request and an independent approval.
 */
@Service
public class BackupQuarantineDeletionApprovalService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;
    private final BackupQuarantineService quarantine;
    private final Duration minimumQuarantineAge;
    private final Duration approvalCoolingPeriod;
    private final Duration integrityMaxAge;

    public BackupQuarantineDeletionApprovalService(JdbcTemplate jdbc,
            PermissionAuthorizationService authorization, UserDataScopeService dataScopes,
            BackupQuarantineService quarantine, @Value("${duno.backup.quarantine-minimum-age:PT30D}") Duration minimumQuarantineAge,
            @Value("${duno.backup.quarantine-deletion-cooling-period:PT7D}") Duration approvalCoolingPeriod,
            @Value("${duno.backup.quarantine-integrity-max-age:PT24H}") Duration integrityMaxAge) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
        this.quarantine = quarantine;
        this.minimumQuarantineAge = minimumQuarantineAge;
        this.approvalCoolingPeriod = approvalCoolingPeriod;
        this.integrityMaxAge = integrityMaxAge;
    }

    @Transactional
    public DeletionRequest request(long quarantineId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        validateConfiguration();
        if (quarantineId < 1) throw new IllegalArgumentException("隔离记录 ID 无效");
        long actor = actorId();

        BackupQuarantineService.QuarantineRecord file = quarantine.verifyIntegrity(quarantineId);
        if (!"MATCH".equals(file.integrityStatus())) {
            throw new IllegalStateException("隔离文件最近一次完整性检查未通过，禁止申请物理删除");
        }
        if (file.lastIntegrityCheckAt() == null
                || file.lastIntegrityCheckAt().isBefore(Instant.now().minus(integrityMaxAge))) {
            throw new IllegalStateException("隔离文件完整性证据已过期，请重新检查后再申请");
        }

        DeletionRequest request;
        try {
            request = jdbc.queryForObject("""
                INSERT INTO duno_backup_quarantine_deletion_request
                    (quarantine_id, backup_artifact_id, evaluation_id, requested_by, status, not_before)
                SELECT q.id, q.backup_artifact_id, q.evaluation_id, ?, 'PENDING',
                       CURRENT_TIMESTAMP + (? * INTERVAL '1 millisecond')
                  FROM duno_backup_quarantine q
                  JOIN duno_backup_retention_reservation r
                    ON r.id = q.retention_reservation_id AND r.status = 'RESERVED' AND r.evaluation_id = q.evaluation_id
                  JOIN duno_backup_retention_evaluation e ON e.id = q.evaluation_id
                   AND e.status = 'SUCCEEDED'
                   AND e.policy_version = (SELECT MAX(version) FROM duno_backup_retention_policy_version)
                   AND e.candidate_snapshot @> to_jsonb(q.backup_artifact_id)
                 WHERE q.id = ? AND q.status = 'QUARANTINED' AND q.evaluation_id IS NOT NULL
                   AND q.integrity_status = 'MATCH'
                   AND q.last_integrity_check_at >= CURRENT_TIMESTAMP - (? * INTERVAL '1 millisecond')
                   AND q.completed_at <= CURRENT_TIMESTAMP - (? * INTERVAL '1 millisecond')
                   AND NOT EXISTS (SELECT 1 FROM duno_backup_restore_execution x
                                    WHERE x.backup_artifact_id = q.backup_artifact_id)
                RETURNING id, quarantine_id, backup_artifact_id, evaluation_id, requested_by, requested_at,
                          not_before, status, approved_by, approved_at, cancelled_by, cancelled_at, executed_at, executed_execution_id
                """, MAPPER, actor, approvalCoolingPeriod.toMillis(), quarantineId,
                integrityMaxAge.toMillis(), minimumQuarantineAge.toMillis());
        } catch (EmptyResultDataAccessException ineligible) {
            throw new IllegalStateException("隔离记录未满足最短隔离期限、完整性、预留或恢复历史要求，不能申请物理删除");
        }
        audit(actor, request, "BACKUP_QUARANTINE_DELETION_REQUESTED");
        return request;
    }

    @Transactional
    public DeletionRequest approve(long requestId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (requestId < 1) throw new IllegalArgumentException("删除申请 ID 无效");
        long actor = actorId();
        DeletionRequest current = find(requestId);
        if (!"PENDING".equals(current.status())) throw new IllegalStateException("删除申请不处于待审批状态");
        requireArtifactWithinCurrentScope(current.artifactId());
        assertCurrentEvaluation(current);
        if (current.requestedBy() == actor) throw new IllegalStateException("物理删除申请人不能审批自己的申请");
        BackupQuarantineService.QuarantineRecord file = quarantine.verifyIntegrity(current.quarantineId());
        if (!"MATCH".equals(file.integrityStatus())
                || file.lastIntegrityCheckAt() == null
                || file.lastIntegrityCheckAt().isBefore(Instant.now().minus(integrityMaxAge))) {
            throw new IllegalStateException("隔离文件完整性检查未通过或证据已过期，不能批准删除");
        }
        int updated = jdbc.update("""
            UPDATE duno_backup_quarantine_deletion_request
               SET status = 'APPROVED', approved_by = ?, approved_at = CURRENT_TIMESTAMP
             WHERE id = ? AND status = 'PENDING' AND requested_by <> ?
               AND not_before <= CURRENT_TIMESTAMP
            """, actor, requestId, actor);
        if (updated != 1) throw new IllegalStateException("尚未达到删除审批时间，或申请状态已变化");
        DeletionRequest saved = find(requestId);
        audit(actor, saved, "BACKUP_QUARANTINE_DELETION_APPROVED");
        return saved;
    }

    @Transactional
    public DeletionRequest cancel(long requestId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (requestId < 1) throw new IllegalArgumentException("删除申请 ID 无效");
        long actor = actorId();
        DeletionRequest current = find(requestId);
        requireArtifactWithinCurrentScope(current.artifactId());
        int updated = jdbc.update("""
            UPDATE duno_backup_quarantine_deletion_request
               SET status = 'CANCELLED', cancelled_by = ?, cancelled_at = CURRENT_TIMESTAMP
             WHERE id = ? AND status = 'PENDING'
            """, actor, requestId);
        if (updated != 1) throw new IllegalStateException("只有待审批的删除申请可以取消");
        DeletionRequest saved = find(requestId);
        audit(actor, saved, "BACKUP_QUARANTINE_DELETION_CANCELLED");
        return saved;
    }

    @Transactional(readOnly = true)
    public List<DeletionRequest> list(int limit) {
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
            SELECT dr.id, dr.quarantine_id, dr.backup_artifact_id, dr.evaluation_id,
                   dr.requested_by, dr.requested_at, dr.not_before, dr.status, dr.approved_by,
                   dr.approved_at, dr.cancelled_by, dr.cancelled_at, dr.executed_at, dr.executed_execution_id
              FROM duno_backup_quarantine_deletion_request dr
              JOIN duno_backup_artifact a ON a.id = dr.backup_artifact_id
              JOIN duno_user owner ON owner.id = a.created_by
             WHERE (? = TRUE OR owner.id = ?
                    OR (? = TRUE AND owner.department_id = ?)
                    OR (? = TRUE AND owner.department_id IN (SELECT id FROM actor_department_tree)))
             ORDER BY dr.id DESC LIMIT ?
            """, MAPPER, scope.departmentId(), scope.all(), scope.actorId(),
                scope.department(), scope.departmentId(), scope.departmentTree(), limit);
    }

    private DeletionRequest find(long id) {
        try {
            return jdbc.queryForObject("""
                SELECT id, quarantine_id, backup_artifact_id, evaluation_id, requested_by, requested_at,
                       not_before, status, approved_by, approved_at, cancelled_by, cancelled_at, executed_at, executed_execution_id
                  FROM duno_backup_quarantine_deletion_request WHERE id = ?
                """, MAPPER, id);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("物理删除申请不存在");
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

    private void assertCurrentEvaluation(DeletionRequest request) {
        Boolean valid = jdbc.queryForObject("""
            SELECT EXISTS (
                SELECT 1
                  FROM duno_backup_quarantine_deletion_request dr
                  JOIN duno_backup_quarantine q ON q.id = dr.quarantine_id
                  JOIN duno_backup_retention_reservation r
                    ON r.id = q.retention_reservation_id AND r.status = 'RESERVED'
                   AND r.evaluation_id = dr.evaluation_id
                  JOIN duno_backup_retention_evaluation e ON e.id = dr.evaluation_id
                   AND e.status = 'SUCCEEDED'
                   AND e.policy_version = (SELECT MAX(version) FROM duno_backup_retention_policy_version)
                   AND e.candidate_snapshot @> to_jsonb(dr.backup_artifact_id)
                 WHERE dr.id = ? AND dr.evaluation_id IS NOT NULL
                   AND q.evaluation_id = dr.evaluation_id
                   AND q.backup_artifact_id = dr.backup_artifact_id
            )
            """, Boolean.class, request.id());
        if (!Boolean.TRUE.equals(valid)) {
            throw new IllegalStateException("删除申请的评估来源已失效或保留策略已更新，拒绝继续审批");
        }
    }

    private static Long nullableLong(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private void validateConfiguration() {
        if (minimumQuarantineAge == null || minimumQuarantineAge.compareTo(Duration.ofDays(30)) < 0
                || minimumQuarantineAge.compareTo(Duration.ofDays(3650)) > 0
                || approvalCoolingPeriod == null || approvalCoolingPeriod.compareTo(Duration.ofDays(7)) < 0
                || approvalCoolingPeriod.compareTo(Duration.ofDays(90)) > 0
                || integrityMaxAge == null || integrityMaxAge.isNegative() || integrityMaxAge.isZero()
                || integrityMaxAge.compareTo(Duration.ofDays(7)) > 0) {
            throw new IllegalStateException("备份隔离删除审批期限配置无效，已拒绝操作");
        }
    }

    private void audit(long actor, DeletionRequest request, String event) {
        jdbc.update("""
            INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
            VALUES (?, ?, ?, jsonb_build_object('deletionRequestId', ?, 'quarantineId', ?,
                'backupArtifactId', ?, 'evaluationId', ?, 'requestedBy', ?, 'status', ?))
            """, event, actor, request.requestedBy(), request.id(), request.quarantineId(),
                request.artifactId(), request.evaluationId(), request.requestedBy(), request.status());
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

    private static final RowMapper<DeletionRequest> MAPPER = (rs, row) -> {
        long approver = rs.getLong("approved_by");
        Long approvedBy = rs.wasNull() ? null : approver;
        java.sql.Timestamp approvedAt = rs.getTimestamp("approved_at");
        long canceller = rs.getLong("cancelled_by");
        Long cancelledBy = rs.wasNull() ? null : canceller;
        java.sql.Timestamp cancelledAt = rs.getTimestamp("cancelled_at");
        java.sql.Timestamp executedAt = rs.getTimestamp("executed_at");
        return new DeletionRequest(rs.getLong("id"), rs.getLong("quarantine_id"),
            rs.getLong("backup_artifact_id"), nullableLong(rs, "evaluation_id"), rs.getLong("requested_by"),
            rs.getTimestamp("requested_at").toInstant(), rs.getTimestamp("not_before").toInstant(),
            rs.getString("status"), approvedBy, approvedAt == null ? null : approvedAt.toInstant(),
            cancelledBy, cancelledAt == null ? null : cancelledAt.toInstant(),
            executedAt == null ? null : executedAt.toInstant(), nullableLong(rs, "executed_execution_id"));
    };

    public record DeletionRequest(long id, long quarantineId, long artifactId, Long evaluationId, long requestedBy,
            Instant requestedAt, Instant notBefore, String status, Long approvedBy, Instant approvedAt,
            Long cancelledBy, Instant cancelledAt, Instant executedAt, Long executedExecutionId) { }
}
