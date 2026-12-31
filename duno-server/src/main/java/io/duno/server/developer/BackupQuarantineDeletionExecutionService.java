package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Executes an already approved quarantine deletion.
 * Database state is committed before unlink; ambiguous/missing files fail closed for manual review.
 */
@Service
public class BackupQuarantineDeletionExecutionService {
    private static final String QUARANTINE_DIRECTORY = ".duno-quarantine";
    private static final int ADVISORY_LOCK_NAMESPACE = 1146441807;
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;
    private final String storageRoot;
    private final Duration integrityMaxAge;
    private final Duration executionTimeout;
    private final TransactionTemplate transactions;
    private final BackupQuarantineStagedFileCleaner stagedFileCleaner;

    public BackupQuarantineDeletionExecutionService(JdbcTemplate jdbc,
            PermissionAuthorizationService authorization, UserDataScopeService dataScopes,
            @Value("${duno.backup.local-storage-root:}") String storageRoot,
            @Value("${duno.backup.quarantine-integrity-max-age:PT24H}") Duration integrityMaxAge,
            @Value("${duno.backup.quarantine-deletion-timeout:PT2H}") Duration executionTimeout,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
        this.storageRoot = storageRoot;
        this.integrityMaxAge = integrityMaxAge;
        this.executionTimeout = executionTimeout;
        this.transactions = new TransactionTemplate(transactionManager);
        this.stagedFileCleaner = new BackupQuarantineStagedFileCleaner(jdbc, storageRoot, transactionManager);
    }

    public Execution execute(long requestId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (requestId < 1) throw new IllegalArgumentException("删除申请 ID 无效");
        validateConfiguration();
        if (storageRoot == null || storageRoot.isBlank()) {
            throw new IllegalStateException("尚未配置本地备份存储根目录，拒绝物理删除");
        }
        long actor = actorId();
        Prepared prepared = transactions.execute(status -> prepare(requestId, actor));
        if (prepared == null) throw new IllegalStateException("无法建立物理删除执行记录");
        return executeUnderAdvisoryLock(prepared, actor);
    }

    public List<Execution> list(int limit) {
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
            SELECT e.id, e.deletion_request_id, e.quarantine_id, e.backup_artifact_id, e.evaluation_id, e.status,
                   e.verified_sha256, e.verified_size_bytes, e.started_at, e.last_heartbeat_at, e.completed_at,
                   e.executed_by, e.error_code, e.recovery_assessment, e.recovery_checked_at,
                   e.recovery_observed_sha256, e.recovery_observed_size_bytes,
                   c.review_id AS retry_review_id, c.prior_execution_id AS retry_of_execution_id
              FROM duno_backup_quarantine_deletion_execution e
              JOIN duno_backup_artifact a ON a.id = e.backup_artifact_id
              JOIN duno_user owner ON owner.id = a.created_by
              LEFT JOIN duno_backup_quarantine_deletion_retry_consumption c ON c.retry_execution_id = e.id
             WHERE (? = TRUE OR owner.id = ?
                    OR (? = TRUE AND owner.department_id = ?)
                    OR (? = TRUE AND owner.department_id IN (SELECT id FROM actor_department_tree)))
             ORDER BY e.id DESC LIMIT ?
            """, MAPPER, scope.departmentId(), scope.all(), scope.actorId(),
                scope.department(), scope.departmentId(), scope.departmentTree(), limit);
    }

    private Execution executeUnderAdvisoryLock(Prepared prepared, long actor) {
        return jdbc.execute((ConnectionCallback<Execution>) connection -> {
            acquireExecutionLock(connection, prepared.executionId());
            ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "duno-quarantine-delete-heartbeat-" + prepared.executionId());
                thread.setDaemon(true);
                return thread;
            });
            heartbeat.scheduleAtFixedRate(() -> refreshHeartbeat(prepared.executionId()),
                    10, 10, TimeUnit.SECONDS);
            boolean policyLockAcquired = false;
            try {
                acquirePolicyMutationLock(connection);
                policyLockAcquired = true;
                Path file = verifiedQuarantineFile(prepared);
                assertCurrentEvaluation(prepared);
                BackupQuarantineFileStager stager = new BackupQuarantineFileStager(Path.of(storageRoot));
                Path stagedFile = stager.stage(file, prepared.executionId(), prepared.sha256(), prepared.sizeBytes());
                Execution completed = transactions.execute(status -> finish(prepared, actor));
                try {
                    Files.deleteIfExists(stagedFile);
                } catch (IOException | RuntimeException cleanupFailure) {
                    System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                            "Deletion committed but staged file cleanup is pending; executionId={0}",
                            prepared.executionId());
                }
                return completed;
            } catch (IOException | NoSuchAlgorithmException | RuntimeException failure) {
                String errorCode = safeError(failure);
                RecoveryEvidence evidence = inspectInterruptedFile(prepared.executionId());
                markFailed(prepared, errorCode, evidence);
                throw new IllegalStateException("物理删除未能确认完成；文件已保留在隔离或暂存区，记录进入人工核查状态", failure);
            } finally {
                heartbeat.shutdownNow();
                if (policyLockAcquired) releasePolicyMutationLock(connection);
                releaseExecutionLock(connection, prepared.executionId());
            }
        });
    }

    private void acquirePolicyMutationLock(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT pg_advisory_lock(730202)")) {
            statement.execute();
        }
    }

    private void releasePolicyMutationLock(Connection connection) {
        try (PreparedStatement statement = connection.prepareStatement("SELECT pg_advisory_unlock(730202)")) {
            statement.execute();
        } catch (SQLException failure) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                    "Could not release retention policy advisory lock after deletion; execution is under manual review");
        }
    }

    private void assertCurrentEvaluation(Prepared prepared) {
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
                 WHERE dr.id = ? AND dr.status = 'APPROVED'
                   AND dr.evaluation_id = ? AND q.evaluation_id = dr.evaluation_id
                   AND q.status = 'DELETING' AND q.backup_artifact_id = dr.backup_artifact_id
            )
            """, Boolean.class, prepared.requestId(), prepared.evaluationId());
        if (!Boolean.TRUE.equals(valid)) {
            throw new IllegalStateException("物理删除评估来源已失效或策略已更新，拒绝删除");
        }
    }

    private static Long nullableLong(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private void acquireExecutionLock(Connection connection, long executionId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pg_advisory_lock((" + ADVISORY_LOCK_NAMESPACE + "::bigint << 32) | (?::bigint & 4294967295))")) {
            statement.setLong(1, executionId);
            statement.execute();
        }
    }

    private void releaseExecutionLock(Connection connection, long executionId) {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pg_advisory_unlock((" + ADVISORY_LOCK_NAMESPACE + "::bigint << 32) | (?::bigint & 4294967295))")) {
            statement.setLong(1, executionId);
            statement.execute();
        } catch (SQLException failure) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                    "Could not release quarantine deletion advisory lock; executionId={0}", executionId);
        }
    }

    private void refreshHeartbeat(long executionId) {
        try {
            jdbc.update("""
                UPDATE duno_backup_quarantine_deletion_execution
                   SET last_heartbeat_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND status = 'PREPARING'
                """, executionId);
        } catch (RuntimeException unavailable) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                    "Could not refresh quarantine deletion heartbeat; executionId={0}", executionId);
        }
    }

    public int reconcileAbandonedExecutions() {
        return reconcileAbandonedExecutionsWithReport().recoveredExecutions();
    }

    void recordReconciliationRun(ReconciliationReport report, long durationMillis,
            String outcome, String errorCode) {
        if (durationMillis < 0 || !List.of("SUCCESS", "DEGRADED", "FAILED").contains(outcome)) {
            throw new IllegalArgumentException("invalid reconciliation run result");
        }
        if ("FAILED".equals(outcome) != (errorCode != null)) {
            throw new IllegalArgumentException("reconciliation failure code must match outcome");
        }
        BackupQuarantineStagedFileCleaner.Inventory inventory = stagedFileCleaner.inventory();
        BackupQuarantineStagedFileCleaner.CleanupResult cleanup =
                report == null ? null : report.stagedFileCleanup();
        if ("SUCCESS".equals(outcome) && (!inventory.available() || inventory.malformedEntries() > 0
                || inventory.unsafeEntries() > 0 || (cleanup != null && cleanup.failures() > 0)
                || (report != null && report.failedExecutions() > 0))) {
            outcome = "DEGRADED";
        }
        Instant completedAt = Instant.now();
        Instant startedAt = completedAt.minusMillis(durationMillis);
        jdbc.update("""
            INSERT INTO duno_backup_quarantine_deletion_reconciliation_run (
                outcome, started_at, duration_ms, stale_candidates, recovered_executions,
                skipped_executions, failed_executions, staged_scanned, staged_deleted,
                staged_preserved, staged_cleanup_failures, pending_executions,
                oldest_pending_heartbeat, staged_inventory_available, staged_inventory_entries,
                staged_inventory_malformed, staged_inventory_unsafe, staged_inventory_oldest_at,
                staged_inventory_oldest_age_ms, error_code
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, outcome, java.sql.Timestamp.from(startedAt), durationMillis,
                report == null ? 0 : report.staleCandidates(),
                report == null ? 0 : report.recoveredExecutions(),
                report == null ? 0 : report.skippedExecutions(),
                report == null ? 0 : report.failedExecutions(),
                cleanup == null ? 0 : cleanup.scanned(),
                cleanup == null ? 0 : cleanup.deleted(),
                cleanup == null ? 0 : cleanup.preserved(),
                cleanup == null ? 0 : cleanup.failures(),
                report == null ? 0 : report.pendingExecutions(),
                report == null || report.oldestPendingHeartbeat() == null ? null
                        : java.sql.Timestamp.from(report.oldestPendingHeartbeat()),
                inventory.available(), inventory.totalEntries(), inventory.malformedEntries(),
                inventory.unsafeEntries(),
                inventory.oldestModifiedAt() == null ? null
                        : java.sql.Timestamp.from(inventory.oldestModifiedAt()),
                inventory.oldestAgeMillis(), errorCode);
    }

    public List<ReconciliationRun> listReconciliationRuns(int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        requireAllScope();
        return jdbc.query("""
            SELECT id, outcome, started_at, completed_at, duration_ms, stale_candidates,
                   recovered_executions, skipped_executions, failed_executions,
                   staged_scanned, staged_deleted, staged_preserved, staged_cleanup_failures,
                   pending_executions, oldest_pending_heartbeat, staged_inventory_available,
                   staged_inventory_entries, staged_inventory_malformed, staged_inventory_unsafe,
                   staged_inventory_oldest_at, staged_inventory_oldest_age_ms, error_code
              FROM duno_backup_quarantine_deletion_reconciliation_run
             ORDER BY id DESC LIMIT ?
            """, (rs, row) -> new ReconciliationRun(
                rs.getLong("id"), rs.getString("outcome"), instant(rs.getTimestamp("started_at")),
                instant(rs.getTimestamp("completed_at")), rs.getLong("duration_ms"),
                rs.getInt("stale_candidates"), rs.getInt("recovered_executions"),
                rs.getInt("skipped_executions"), rs.getInt("failed_executions"),
                rs.getInt("staged_scanned"), rs.getInt("staged_deleted"),
                rs.getInt("staged_preserved"), rs.getInt("staged_cleanup_failures"),
                rs.getLong("pending_executions"), instant(rs.getTimestamp("oldest_pending_heartbeat")),
                rs.getBoolean("staged_inventory_available"), rs.getInt("staged_inventory_entries"),
                rs.getInt("staged_inventory_malformed"), rs.getInt("staged_inventory_unsafe"),
                instant(rs.getTimestamp("staged_inventory_oldest_at")),
                rs.getLong("staged_inventory_oldest_age_ms"), rs.getString("error_code")), limit);
    }

    /**
     * Read-only operational snapshot. A stale heartbeat is only a reconciliation candidate;
     * the reconciler still has to acquire the PostgreSQL session lock before changing state.
     */
    public ReconciliationStatus reconciliationStatus() {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        requireAllScope();
        long staleAfter = staleAfterMillis(executionTimeout);
        ReconciliationStatus databaseStatus = jdbc.queryForObject("""
            SELECT COUNT(*) FILTER (WHERE e.status = 'PREPARING') AS pending_executions,
                   COUNT(*) FILTER (WHERE e.status = 'PREPARING'
                       AND e.last_heartbeat_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 millisecond'))
                       AS stale_heartbeat_candidates,
                   MIN(e.last_heartbeat_at) FILTER (WHERE e.status = 'PREPARING') AS oldest_pending_heartbeat,
                   COUNT(*) FILTER (WHERE e.status = 'FAILED'
                       AND NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_review r
                                        WHERE r.deletion_execution_id = e.id)) AS awaiting_manual_review,
                   COUNT(*) FILTER (WHERE e.status = 'FAILED' AND e.recovery_assessment = 'STAGED_MATCH'
                       AND NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_review r
                                        WHERE r.deletion_execution_id = e.id)) AS staged_match,
                   COUNT(*) FILTER (WHERE e.status = 'FAILED' AND e.recovery_assessment = 'STAGED_MISMATCH'
                       AND NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_review r
                                        WHERE r.deletion_execution_id = e.id)) AS staged_mismatch,
                   COUNT(*) FILTER (WHERE e.status = 'FAILED' AND e.recovery_assessment = 'AMBIGUOUS_COPIES'
                       AND NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_review r
                                        WHERE r.deletion_execution_id = e.id)) AS ambiguous_copies,
                   COUNT(*) FILTER (WHERE e.status = 'FAILED' AND e.recovery_assessment = 'PRESENT_MATCH'
                       AND NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_review r
                                        WHERE r.deletion_execution_id = e.id)) AS original_match,
                   COUNT(*) FILTER (WHERE e.status = 'FAILED' AND e.recovery_assessment = 'PRESENT_MISMATCH'
                       AND NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_review r
                                        WHERE r.deletion_execution_id = e.id)) AS original_mismatch,
                   COUNT(*) FILTER (WHERE e.status = 'FAILED' AND e.recovery_assessment = 'MISSING'
                       AND NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_review r
                                        WHERE r.deletion_execution_id = e.id)) AS missing_files,
                   COUNT(*) FILTER (WHERE e.status = 'FAILED'
                       AND (e.recovery_assessment IS NULL OR e.recovery_assessment NOT IN
                           ('STAGED_MATCH', 'STAGED_MISMATCH', 'AMBIGUOUS_COPIES',
                            'UNAVAILABLE', 'UNSAFE_PATH', 'PRESENT_MATCH', 'PRESENT_MISMATCH', 'MISSING'))
                       AND NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_review r
                                        WHERE r.deletion_execution_id = e.id)) AS unclassified,
                   COUNT(*) FILTER (WHERE e.status = 'FAILED'
                       AND e.recovery_assessment IN ('UNAVAILABLE', 'UNSAFE_PATH')
                       AND NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_review r
                                        WHERE r.deletion_execution_id = e.id)) AS unsafe_or_unavailable
              FROM duno_backup_quarantine_deletion_execution e
            """, (rs, row) -> new ReconciliationStatus(
                rs.getLong("pending_executions"),
                rs.getLong("stale_heartbeat_candidates"),
                instant(rs.getTimestamp("oldest_pending_heartbeat")),
                rs.getLong("awaiting_manual_review"),
                rs.getLong("staged_match"),
                rs.getLong("staged_mismatch"),
                rs.getLong("ambiguous_copies"),
                rs.getLong("unsafe_or_unavailable"),
                rs.getLong("original_match"),
                rs.getLong("original_mismatch"),
                rs.getLong("missing_files"),
                rs.getLong("unclassified"),
                staleAfter, new BackupQuarantineStagedFileCleaner.Inventory(false, 0, 0, 0, null, 0)), staleAfter);
        return new ReconciliationStatus(databaseStatus.pendingExecutions(),
                databaseStatus.staleHeartbeatCandidates(), databaseStatus.oldestPendingHeartbeat(),
                databaseStatus.awaitingManualReview(), databaseStatus.stagedMatch(),
                databaseStatus.stagedMismatch(), databaseStatus.ambiguousCopies(),
                databaseStatus.unsafeOrUnavailable(), databaseStatus.originalMatch(),
                databaseStatus.originalMismatch(), databaseStatus.missingFiles(),
                databaseStatus.unclassified(), databaseStatus.staleAfterMillis(),
                stagedFileCleaner.inventory());
    }

    BackupQuarantineStagedFileCleaner.Inventory stagedFileInventoryForReconciliation() {
        return stagedFileCleaner.inventory();
    }

    public ReconciliationReport reconcileAbandonedExecutionsWithReport() {
        long staleAfterMillis = staleAfterMillis(executionTimeout);
        List<Long> staleIds = jdbc.query("""
            SELECT id FROM duno_backup_quarantine_deletion_execution
             WHERE status = 'PREPARING'
               AND last_heartbeat_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 millisecond')
             ORDER BY id
            """, (rs, row) -> rs.getLong(1), staleAfterMillis);
        int recovered = 0;
        int skipped = 0;
        int failures = 0;
        for (Long executionId : staleIds) {
            try {
                Boolean recoveredOne = jdbc.execute((ConnectionCallback<Boolean>) connection -> {
                    if (!tryAcquireExecutionLock(connection, executionId)) return false;
                    try {
                        RecoveryEvidence evidence = inspectInterruptedFile(executionId);
                        Boolean result = transactions.execute(status -> {
                            int execution = jdbc.update("""
                                UPDATE duno_backup_quarantine_deletion_execution
                                   SET status = 'FAILED', completed_at = CURRENT_TIMESTAMP,
                                       last_heartbeat_at = CURRENT_TIMESTAMP, error_code = 'EXECUTION_INTERRUPTED',
                                       recovery_assessment = ?, recovery_checked_at = CURRENT_TIMESTAMP,
                                       recovery_observed_sha256 = ?, recovery_observed_size_bytes = ?
                                 WHERE id = ? AND status = 'PREPARING'
                                   AND last_heartbeat_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 millisecond')
                                """, evidence.assessment(), evidence.observedSha256(), evidence.observedSizeBytes(),
                                executionId, staleAfterMillis);
                            if (execution != 1) return false;
                            int quarantine = jdbc.update("""
                                UPDATE duno_backup_quarantine
                                   SET status = 'DELETE_FAILED', last_error = 'EXECUTION_INTERRUPTED'
                                 WHERE id = (SELECT quarantine_id
                                               FROM duno_backup_quarantine_deletion_execution WHERE id = ?)
                                   AND status = 'DELETING'
                                """, executionId);
                            if (quarantine != 1) {
                                throw new IllegalStateException("孤立删除执行记录与隔离状态不一致；事务已回滚");
                            }
                            appendInterruptedAudit(executionId);
                            return true;
                        });
                        return Boolean.TRUE.equals(result);
                    } finally {
                        releaseExecutionLock(connection, executionId);
                    }
                });
                if (Boolean.TRUE.equals(recoveredOne)) recovered++;
                else skipped++;
            } catch (RuntimeException failure) {
                failures++;
                System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                        "Could not reconcile interrupted quarantine deletion; executionId={0}. "
                                + "The row remains protected for a later retry or manual investigation.",
                        executionId);
            }
        }
        BackupQuarantineStagedFileCleaner.CleanupResult cleanup =
                stagedFileCleaner.cleanupCommittedStagedFiles();
        PendingExecutionSummary pending = jdbc.queryForObject("""
            SELECT COUNT(*) AS pending_count, MIN(last_heartbeat_at) AS oldest_heartbeat
              FROM duno_backup_quarantine_deletion_execution
             WHERE status = 'PREPARING'
            """, (rs, row) -> new PendingExecutionSummary(
                rs.getLong("pending_count"),
                rs.getTimestamp("oldest_heartbeat") == null
                        ? null : rs.getTimestamp("oldest_heartbeat").toInstant()));
        return new ReconciliationReport(staleIds.size(), recovered, skipped, failures,
                cleanup, pending.pendingCount(), pending.oldestHeartbeat());
    }

    void appendInterruptedAudit(long executionId) {
        int inserted = jdbc.update("""
            INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
            SELECT 'BACKUP_QUARANTINE_FILE_DELETE_INTERRUPTED', NULL, NULL, jsonb_build_object(
                'deletionRequestId', e.deletion_request_id,
                'deletionExecutionId', e.id,
                'quarantineId', e.quarantine_id,
                'backupArtifactId', e.backup_artifact_id,
                'evaluationId', e.evaluation_id,
                'reason', e.error_code,
                'recoveryAssessment', e.recovery_assessment,
                'expectedSha256', e.verified_sha256,
                'expectedSizeBytes', e.verified_size_bytes,
                'observedSha256', e.recovery_observed_sha256,
                'observedSizeBytes', e.recovery_observed_size_bytes)
              FROM duno_backup_quarantine_deletion_execution e
             WHERE e.id = ? AND e.status = 'FAILED'
               AND e.error_code = 'EXECUTION_INTERRUPTED'
               AND e.recovery_checked_at IS NOT NULL
            """, executionId);
        if (inserted != 1) {
            throw new IllegalStateException("中断删除安全审计写入失败；恢复事务已回滚");
        }
    }

    private RecoveryEvidence inspectInterruptedFile(long executionId) {
        RecoveryCandidate candidate = jdbc.queryForObject("""
            SELECT q.quarantine_relative_path, e.verified_sha256, e.verified_size_bytes
              FROM duno_backup_quarantine_deletion_execution e
              JOIN duno_backup_quarantine q ON q.id = e.quarantine_id
             WHERE e.id = ? AND e.status = 'PREPARING'
            """, (rs, row) -> new RecoveryCandidate(
                rs.getString("quarantine_relative_path"), rs.getString("verified_sha256"),
                rs.getLong("verified_size_bytes")), executionId);
        if (storageRoot == null || storageRoot.isBlank()) {
            return new RecoveryEvidence("UNAVAILABLE", null, null);
        }
        try {
            Path root = Path.of(storageRoot).toRealPath();
            Path directory = root.resolve(QUARANTINE_DIRECTORY);
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(directory)
                    || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                    || !directory.toRealPath().equals(directory)) {
                return new RecoveryEvidence("UNSAFE_PATH", null, null);
            }
            if (candidate.relativePath() == null || candidate.relativePath().indexOf('\\') >= 0) {
                return new RecoveryEvidence("UNSAFE_PATH", null, null);
            }
            Path relative = Path.of(candidate.relativePath());
            if (relative.isAbsolute() || relative.getNameCount() != 2
                    || !QUARANTINE_DIRECTORY.equals(relative.getName(0).toString())) {
                return new RecoveryEvidence("UNSAFE_PATH", null, null);
            }
            Path original = root.resolve(relative).normalize();
            if (!original.startsWith(directory) || !original.getParent().equals(directory)) {
                return new RecoveryEvidence("UNSAFE_PATH", null, null);
            }

            BackupQuarantineFileStager stager =
                    new BackupQuarantineFileStager(Path.of(storageRoot));
            Path staged = stager.stagedPath(executionId);
            boolean stagedExists = Files.exists(staged, LinkOption.NOFOLLOW_LINKS);
            boolean originalExists = Files.exists(original, LinkOption.NOFOLLOW_LINKS);
            if (stagedExists && originalExists) {
                // A crash can occur after no-replace hard-link publication but before
                // unlinking the original name. Two names for the same regular file are
                // a recoverable intermediate state; independent files remain ambiguous.
                if (Files.isSymbolicLink(original) || Files.isSymbolicLink(staged)
                        || !Files.isRegularFile(original, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) {
                    return new RecoveryEvidence("UNSAFE_PATH", null, null);
                }
                String bothLocation = classifyRecoveryLocation(true, true, Files.isSameFile(original, staged));
                if ("STAGED".equals(bothLocation)) {
                    return classifyStagedEvidence(inspectEvidenceFile(staged, candidate));
                }
                return new RecoveryEvidence("AMBIGUOUS_COPIES", null, null);
            }
            String location = classifyRecoveryLocation(originalExists, stagedExists);
            if ("STAGED".equals(location)) {
                RecoveryEvidence evidence = inspectEvidenceFile(staged, candidate);
                return classifyStagedEvidence(evidence);
            }
            if ("ORIGINAL".equals(location)) {
                return inspectEvidenceFile(original, candidate);
            }
            if ("MISSING".equals(location)
                    && Files.notExists(staged, LinkOption.NOFOLLOW_LINKS)
                    && Files.notExists(original, LinkOption.NOFOLLOW_LINKS)) {
                return new RecoveryEvidence("MISSING", null, null);
            }
            return new RecoveryEvidence("UNAVAILABLE", null, null);
        } catch (IOException | NoSuchAlgorithmException | RuntimeException unavailable) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                    "Could not inspect quarantined or staged file after interrupted deletion; executionId={0}", executionId);
            return new RecoveryEvidence("UNAVAILABLE", null, null);
        }
    }

    static RecoveryEvidence classifyStagedEvidence(RecoveryEvidence evidence) {
        if ("PRESENT_MATCH".equals(evidence.assessment())) {
            return new RecoveryEvidence("STAGED_MATCH", evidence.observedSha256(), evidence.observedSizeBytes());
        }
        if ("PRESENT_MISMATCH".equals(evidence.assessment())) {
            return new RecoveryEvidence("STAGED_MISMATCH", evidence.observedSha256(), evidence.observedSizeBytes());
        }
        // Preserve UNSAFE_PATH and UNAVAILABLE; never disguise an unsafe entry as a digest mismatch.
        return evidence;
    }

    static String classifyRecoveryLocation(boolean originalExists, boolean stagedExists) {
        return classifyRecoveryLocation(originalExists, stagedExists, false);
    }

    static String classifyRecoveryLocation(boolean originalExists, boolean stagedExists, boolean sameFile) {
        if (originalExists && stagedExists) return sameFile ? "STAGED" : "AMBIGUOUS_COPIES";
        if (stagedExists) return "STAGED";
        if (originalExists) return "ORIGINAL";
        return "MISSING";
    }

    private RecoveryEvidence inspectEvidenceFile(Path file, RecoveryCandidate candidate)
            throws IOException, NoSuchAlgorithmException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return new RecoveryEvidence("UNSAFE_PATH", null, null);
        }
        long observedSize = Files.size(file);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        String observedSha = HexFormat.of().formatHex(digest.digest());
        return classifyRecoveryEvidence(candidate.sha256(), candidate.sizeBytes(), observedSha, observedSize);
    }

    static RecoveryEvidence classifyRecoveryEvidence(
            String expectedSha256, long expectedSizeBytes, String observedSha256, long observedSizeBytes) {
        boolean matches = expectedSha256 != null && expectedSha256.equalsIgnoreCase(observedSha256)
                && expectedSizeBytes == observedSizeBytes;
        return new RecoveryEvidence(matches ? "PRESENT_MATCH" : "PRESENT_MISMATCH",
                observedSha256, observedSizeBytes);
    }

    private boolean tryAcquireExecutionLock(Connection connection, long executionId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pg_try_advisory_lock((" + ADVISORY_LOCK_NAMESPACE + "::bigint << 32) | (?::bigint & 4294967295))")) {
            statement.setLong(1, executionId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) throw new SQLException("Could not inspect deletion execution lock");
                return rows.getBoolean(1);
            }
        }
    }

    static long staleAfterMillis(Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalStateException("DUNO_BACKUP_QUARANTINE_DELETION_TIMEOUT must be positive");
        }
        try {
            return timeout.plus(Duration.ofMinutes(5)).toMillis();
        } catch (ArithmeticException overflow) {
            throw new IllegalStateException("DUNO_BACKUP_QUARANTINE_DELETION_TIMEOUT is too large", overflow);
        }
    }

    private Prepared prepare(long requestId, long actor) {
        Request request;
        try {
            request = jdbc.queryForObject("""
                SELECT r.id AS request_id, r.quarantine_id, r.backup_artifact_id, r.evaluation_id, r.status AS request_status,
                       q.status AS quarantine_status, q.quarantine_relative_path, q.sha256, q.size_bytes,
                       q.integrity_status, q.last_integrity_check_at, q.completed_at AS quarantined_at,
                       q.retention_reservation_id, tr.status AS reservation_status
                  FROM duno_backup_quarantine_deletion_request r
                  JOIN duno_backup_quarantine q ON q.id = r.quarantine_id
                  JOIN duno_backup_retention_reservation tr ON tr.id = q.retention_reservation_id
                  JOIN duno_backup_retention_evaluation e ON e.id = r.evaluation_id
                   AND e.status = 'SUCCEEDED'
                   AND e.policy_version = (SELECT MAX(version) FROM duno_backup_retention_policy_version)
                   AND e.candidate_snapshot @> to_jsonb(r.backup_artifact_id)
                 WHERE r.id = ? AND r.evaluation_id IS NOT NULL
                   AND q.evaluation_id = r.evaluation_id AND tr.evaluation_id = r.evaluation_id
                 FOR UPDATE OF r, q, tr
                """, (rs, row) -> new Request(
                    rs.getLong("request_id"), rs.getLong("quarantine_id"), rs.getLong("backup_artifact_id"),
                    rs.getString("request_status"), rs.getString("quarantine_status"),
                    rs.getString("quarantine_relative_path"), rs.getString("sha256"), rs.getLong("size_bytes"),
                    rs.getString("integrity_status"), instant(rs.getTimestamp("last_integrity_check_at")),
                    instant(rs.getTimestamp("quarantined_at")), rs.getLong("retention_reservation_id"),
                    rs.getString("reservation_status"), rs.getLong("evaluation_id")), requestId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("删除申请或对应隔离记录不存在");
        }
        requireArtifactWithinCurrentScope(request.artifactId());
        if (!"APPROVED".equals(request.requestStatus())) {
            throw new IllegalStateException("只有双人审批通过的删除申请可以执行");
        }
        if (!"QUARANTINED".equals(request.quarantineStatus())
                && !"DELETE_FAILED".equals(request.quarantineStatus())) {
            throw new IllegalStateException("隔离文件当前状态不允许执行删除");
        }
        Long retryReviewId = null;
        Long retryOfExecutionId = null;
        if ("DELETE_FAILED".equals(request.quarantineStatus())) {
            RetryApproval approval;
            try {
                approval = jdbc.queryForObject("""
                    SELECT e.id AS prior_execution_id, r.id AS review_id
                      FROM duno_backup_quarantine_deletion_execution e
                      JOIN duno_backup_quarantine_deletion_review r
                        ON r.deletion_execution_id = e.id AND r.disposition = 'RETRY_APPROVED'
                     WHERE e.quarantine_id = ? AND e.status = 'FAILED'
                       AND e.error_code IN ('EXECUTION_INTERRUPTED', 'FILESYSTEM_DELETE_FAILED')
                       AND e.recovery_assessment = 'PRESENT_MATCH'
                       AND e.id = (SELECT MAX(latest.id)
                                     FROM duno_backup_quarantine_deletion_execution latest
                                    WHERE latest.quarantine_id = e.quarantine_id)
                     FOR UPDATE OF e, r
                    """, (rs, row) -> new RetryApproval(rs.getLong("review_id"),
                        rs.getLong("prior_execution_id")), request.quarantineId());
            } catch (EmptyResultDataAccessException missingApproval) {
                throw new IllegalStateException("中断删除任务必须先由独立审核人确认文件摘要匹配并批准重试");
            }
            retryReviewId = approval.reviewId();
            retryOfExecutionId = approval.priorExecutionId();
        }
        if (!"RESERVED".equals(request.reservationStatus())) {
            throw new IllegalStateException("清理预留已释放或状态异常，拒绝删除");
        }
        if (!"MATCH".equals(request.integrityStatus()) || request.lastIntegrityCheckAt() == null
                || request.lastIntegrityCheckAt().isBefore(Instant.now().minus(integrityMaxAge))) {
            throw new IllegalStateException("最近一次文件完整性证据缺失或已过期，拒绝删除");
        }
        if (request.quarantinedAt() == null
                || request.quarantinedAt().isAfter(Instant.now().minus(Duration.ofDays(30)))) {
            throw new IllegalStateException("隔离期限不足30天，拒绝删除");
        }
        Boolean restoreExists = jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM duno_backup_restore_execution WHERE backup_artifact_id = ?)
            """, Boolean.class, request.artifactId());
        if (Boolean.TRUE.equals(restoreExists)) {
            throw new IllegalStateException("备份存在恢复执行历史，拒绝物理删除");
        }
        int changed = jdbc.update("""
            UPDATE duno_backup_quarantine SET status = 'DELETING', last_error = NULL
             WHERE id = ? AND status IN ('QUARANTINED', 'DELETE_FAILED')
            """, request.quarantineId());
        if (changed != 1) throw new IllegalStateException("隔离记录状态已变化，拒绝并发删除");
        Execution execution = jdbc.queryForObject("""
            INSERT INTO duno_backup_quarantine_deletion_execution
                (deletion_request_id, quarantine_id, backup_artifact_id, evaluation_id, status,
                 verified_sha256, verified_size_bytes, executed_by)
            VALUES (?, ?, ?, ?, 'PREPARING', ?, ?, ?)
            RETURNING id, deletion_request_id, quarantine_id, backup_artifact_id, evaluation_id, status,
                      verified_sha256, verified_size_bytes, started_at, last_heartbeat_at, completed_at, executed_by, error_code,
                      recovery_assessment, recovery_checked_at, recovery_observed_sha256, recovery_observed_size_bytes,
                      NULL::BIGINT AS retry_review_id, NULL::BIGINT AS retry_of_execution_id
            """, MAPPER, request.id(), request.quarantineId(), request.artifactId(), request.evaluationId(),
            request.sha256(), request.sizeBytes(), actor);
        if (retryReviewId != null) {
            int consumed = jdbc.update("""
                INSERT INTO duno_backup_quarantine_deletion_retry_consumption
                    (review_id, prior_execution_id, retry_execution_id, consumed_by)
                VALUES (?, ?, ?, ?)
                """, retryReviewId, retryOfExecutionId, execution.id(), actor);
            if (consumed != 1) throw new IllegalStateException("重试批准消费记录写入失败，拒绝继续删除");
        }
        return new Prepared(execution.id(), request.id(), request.quarantineId(), request.artifactId(),
            request.relativePath(), request.sha256(), request.sizeBytes(), request.reservationId(),
            request.evaluationId(), retryReviewId, retryOfExecutionId);
    }

    private Path verifiedQuarantineFile(Prepared prepared) throws IOException {
        Path root = Path.of(storageRoot).toRealPath();
        Path directory = root.resolve(QUARANTINE_DIRECTORY);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)
                || !directory.toRealPath().equals(directory)) {
            throw new IllegalStateException("隔离目录不是安全的本地目录");
        }
        Path relative = Path.of(prepared.relativePath());
        if (relative.isAbsolute() || relative.getNameCount() != 2
                || !QUARANTINE_DIRECTORY.equals(relative.getName(0).toString())
                || prepared.relativePath().indexOf('\\') >= 0) {
            throw new IllegalStateException("隔离文件路径不符合受控目录规则");
        }
        Path file = root.resolve(relative).normalize();
        if (!file.startsWith(directory) || Files.isSymbolicLink(file)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("隔离文件缺失或不是安全的普通文件");
        }
        if (Files.size(file) != prepared.sizeBytes()) {
            throw new IllegalStateException("隔离文件大小与不可变清单不一致");
        }
        // The stager performs the authoritative SHA-256 checks around no-replace
        // hard-link publication and original-name unlink, avoiding a redundant digest here.
        return file;
    }

    private Execution finish(Prepared prepared, long actor) {
        int execution = jdbc.update("""
            UPDATE duno_backup_quarantine_deletion_execution
               SET status = 'SUCCEEDED', completed_at = CURRENT_TIMESTAMP,
                   last_heartbeat_at = CURRENT_TIMESTAMP
             WHERE id = ? AND status = 'PREPARING'
            """, prepared.executionId());
        if (execution != 1) throw new IllegalStateException("文件已删除，但执行记录提交失败，需要人工核查");
        int q = jdbc.update("""
            UPDATE duno_backup_quarantine
               SET status = 'DELETED', last_error = NULL
             WHERE id = ? AND status = 'DELETING'
            """, prepared.quarantineId());
        if (q != 1) throw new IllegalStateException("文件已删除，但隔离状态提交失败，需要人工核查");
        int reservation = jdbc.update("""
            UPDATE duno_backup_retention_reservation
               SET status = 'RELEASED', released_by = ?, released_at = CURRENT_TIMESTAMP
             WHERE id = ? AND status = 'RESERVED'
            """, actor, prepared.reservationId());
        if (reservation != 1) throw new IllegalStateException("文件已删除，但清理预留释放失败，需要人工核查");
        int request = jdbc.update("""
            UPDATE duno_backup_quarantine_deletion_request
               SET status = 'EXECUTED', executed_at = CURRENT_TIMESTAMP, executed_execution_id = ?
             WHERE id = ? AND status = 'APPROVED'
            """, prepared.executionId(), prepared.requestId());
        if (request != 1) throw new IllegalStateException("文件已删除，但删除申请终态提交失败，需要人工核查");
        jdbc.update("""
            INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
            VALUES ('BACKUP_QUARANTINE_FILE_DELETED', ?, ?, jsonb_build_object(
                'deletionRequestId', ?, 'deletionExecutionId', ?, 'quarantineId', ?,
                'backupArtifactId', ?, 'evaluationId', ?, 'sha256', ?, 'sizeBytes', ?))
            """, actor, actor, prepared.requestId(), prepared.executionId(),
                prepared.quarantineId(), prepared.artifactId(), prepared.evaluationId(), prepared.sha256(), prepared.sizeBytes());
        return jdbc.queryForObject("""
            SELECT e.id, e.deletion_request_id, e.quarantine_id, e.backup_artifact_id, e.evaluation_id, e.status,
                   e.verified_sha256, e.verified_size_bytes, e.started_at, e.last_heartbeat_at, e.completed_at,
                   e.executed_by, e.error_code, e.recovery_assessment, e.recovery_checked_at,
                   e.recovery_observed_sha256, e.recovery_observed_size_bytes,
                   c.review_id AS retry_review_id, c.prior_execution_id AS retry_of_execution_id
              FROM duno_backup_quarantine_deletion_execution e
              LEFT JOIN duno_backup_quarantine_deletion_retry_consumption c
                ON c.retry_execution_id = e.id
             WHERE e.id = ?
            """, MAPPER, prepared.executionId());
    }

    private void markFailed(Prepared prepared, String errorCode, RecoveryEvidence evidence) {
        transactions.executeWithoutResult(status -> {
            int execution = jdbc.update("""
                UPDATE duno_backup_quarantine_deletion_execution
                   SET status = 'FAILED', completed_at = CURRENT_TIMESTAMP,
                       last_heartbeat_at = CURRENT_TIMESTAMP, error_code = ?,
                       recovery_assessment = ?, recovery_checked_at = CURRENT_TIMESTAMP,
                       recovery_observed_sha256 = ?, recovery_observed_size_bytes = ?
                 WHERE id = ? AND status = 'PREPARING'
                """, errorCode, evidence.assessment(), evidence.observedSha256(),
                    evidence.observedSizeBytes(), prepared.executionId());
            if (execution != 1) {
                throw new IllegalStateException("删除执行记录状态已变化，失败处置事务已回滚");
            }
            int quarantine = jdbc.update("""
                UPDATE duno_backup_quarantine SET status = 'DELETE_FAILED', last_error = ?
                 WHERE id = ? AND status = 'DELETING'
                """, errorCode, prepared.quarantineId());
            if (quarantine != 1) {
                throw new IllegalStateException("隔离记录状态与删除执行不一致，失败处置事务已回滚");
            }
            int audit = jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('BACKUP_QUARANTINE_FILE_DELETE_FAILED', ?, ?, jsonb_build_object(
                    'deletionRequestId', ?, 'deletionExecutionId', ?, 'quarantineId', ?, 'evaluationId', ?, 'reason', ?))
                """, actorId(), actorId(), prepared.requestId(), prepared.executionId(),
                    prepared.quarantineId(), prepared.evaluationId(), errorCode);
            if (audit != 1) {
                throw new IllegalStateException("删除失败安全审计写入失败，失败处置事务已回滚");
            }
        });
    }

    private UserDataScopeService.UserScope requireCurrentScope() {
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        if (scope == null) throw new IdentityAccessDeniedException("无法解析当前账户数据范围，已拒绝访问");
        return scope;
    }

    private void requireAllScope() {
        if (!requireCurrentScope().all()) {
            throw new IdentityAccessDeniedException("全平台恢复对账数据仅允许 ALL 数据范围账户查看");
        }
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

    private void validateConfiguration() {
        if (integrityMaxAge == null || integrityMaxAge.isNegative() || integrityMaxAge.isZero()
                || integrityMaxAge.compareTo(Duration.ofDays(1)) > 0
                || executionTimeout == null || executionTimeout.isNegative() || executionTimeout.isZero()
                || executionTimeout.compareTo(Duration.ofDays(7)) > 0) {
            throw new IllegalStateException("隔离文件完整性证据有效期配置无效，拒绝删除");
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

    private static Instant instant(java.sql.Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static String safeError(Throwable failure) {
        if (failure instanceof NoSuchAlgorithmException) return "SHA256_UNAVAILABLE";
        if (failure instanceof IOException) return "FILESYSTEM_DELETE_FAILED";
        String message = failure.getMessage();
        if (message == null || message.isBlank()) return "DELETE_VALIDATION_FAILED";
        if (message.contains("SHA-256")) return "DIGEST_MISMATCH";
        if (message.contains("大小")) return "SIZE_MISMATCH";
        if (message.contains("缺失")) return "FILE_MISSING_OR_UNSAFE";
        return "DELETE_VALIDATION_FAILED";
    }

    private static final RowMapper<Execution> MAPPER = (rs, row) -> new Execution(
        rs.getLong("id"), rs.getLong("deletion_request_id"), rs.getLong("quarantine_id"),
        rs.getLong("backup_artifact_id"), nullableLong(rs, "evaluation_id"), rs.getString("status"), rs.getString("verified_sha256"),
        rs.getLong("verified_size_bytes"), rs.getTimestamp("started_at").toInstant(),
        instant(rs.getTimestamp("last_heartbeat_at")), instant(rs.getTimestamp("completed_at")),
        rs.getLong("executed_by"), rs.getString("error_code"),
        rs.getString("recovery_assessment"), instant(rs.getTimestamp("recovery_checked_at")),
        rs.getString("recovery_observed_sha256"), nullableLong(rs, "recovery_observed_size_bytes"),
        nullableLong(rs, "retry_review_id"), nullableLong(rs, "retry_of_execution_id"));

    private record RecoveryCandidate(String relativePath, String sha256, long sizeBytes) { }
    record RecoveryEvidence(String assessment, String observedSha256, Long observedSizeBytes) { }

    private record Request(long id, long quarantineId, long artifactId, String requestStatus,
            String quarantineStatus, String relativePath, String sha256, long sizeBytes,
            String integrityStatus, Instant lastIntegrityCheckAt, Instant quarantinedAt,
            long reservationId, String reservationStatus, long evaluationId) { }
    private record RetryApproval(long reviewId, long priorExecutionId) { }
    private record Prepared(long executionId, long requestId, long quarantineId, long artifactId,
            String relativePath, String sha256, long sizeBytes, long reservationId, long evaluationId,
            Long retryReviewId, Long retryOfExecutionId) { }
    public record PendingExecutionSummary(long pendingCount, Instant oldestHeartbeat) { }

    public record ReconciliationStatus(long pendingExecutions, long staleHeartbeatCandidates,
            Instant oldestPendingHeartbeat, long awaitingManualReview, long stagedMatch,
            long stagedMismatch, long ambiguousCopies, long unsafeOrUnavailable,
            long originalMatch, long originalMismatch, long missingFiles, long unclassified,
            long staleAfterMillis, BackupQuarantineStagedFileCleaner.Inventory stagedFileInventory) { }

    public record ReconciliationRun(long id, String outcome, Instant startedAt, Instant completedAt,
            long durationMs, int staleCandidates, int recoveredExecutions, int skippedExecutions,
            int failedExecutions, int stagedScanned, int stagedDeleted, int stagedPreserved,
            int stagedCleanupFailures, long pendingExecutions, Instant oldestPendingHeartbeat,
            boolean stagedInventoryAvailable, int stagedInventoryEntries, int stagedInventoryMalformed,
            int stagedInventoryUnsafe, Instant stagedInventoryOldestAt, long stagedInventoryOldestAgeMillis,
            String errorCode) { }

    public record ReconciliationReport(int staleCandidates, int recoveredExecutions,
            int skippedExecutions, int failedExecutions,
            BackupQuarantineStagedFileCleaner.CleanupResult stagedFileCleanup,
            long pendingExecutions, Instant oldestPendingHeartbeat) { }

    public record Execution(long id, long deletionRequestId, long quarantineId, long artifactId, Long evaluationId,
            String status, String verifiedSha256, long verifiedSizeBytes, Instant startedAt,
            Instant lastHeartbeatAt, Instant completedAt, long executedBy, String errorCode,
            String recoveryAssessment, Instant recoveryCheckedAt, String recoveryObservedSha256,
            Long recoveryObservedSizeBytes, Long retryReviewId, Long retryOfExecutionId) { }
}
