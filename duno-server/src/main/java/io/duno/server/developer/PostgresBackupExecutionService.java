package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

@Service
public class PostgresBackupExecutionService {
    private static final System.Logger LOGGER = System.getLogger(PostgresBackupExecutionService.class.getName());
    private final JdbcTemplate jdbc;
    private final BackupArtifactService artifacts;
    private final PostgresBackupSnapshotService snapshots;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;
    private final String storageRoot;
    private final String pgDumpPath;
    private final String databaseUrl;
    private final String databaseUsername;
    private final String databasePassword;
    private final long maxBytes;
    private final Duration timeout;
    @Value("${duno.backup.scheduled-actor-username:}")
    private String scheduledActorUsername;

    public PostgresBackupExecutionService(JdbcTemplate jdbc, BackupArtifactService artifacts,
            PostgresBackupSnapshotService snapshots, PermissionAuthorizationService authorization,
            UserDataScopeService dataScopes,
            @Value("${duno.backup.local-storage-root:}") String storageRoot,
            @Value("${duno.backup.pg-dump-path:pg_dump}") String pgDumpPath,
            @Value("${spring.datasource.url}") String databaseUrl,
            @Value("${spring.datasource.username}") String databaseUsername,
            @Value("${spring.datasource.password:}") String databasePassword,
            @Value("${duno.backup.upload-max-bytes:10737418240}") long maxBytes,
            @Value("${duno.backup.execution-timeout:PT2H}") Duration timeout) {
        this.jdbc = jdbc;
        this.artifacts = artifacts;
        this.snapshots = snapshots;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
        this.storageRoot = storageRoot;
        this.pgDumpPath = pgDumpPath;
        this.databaseUrl = databaseUrl;
        this.databaseUsername = databaseUsername;
        this.databasePassword = databasePassword;
        this.maxBytes = maxBytes;
        this.timeout = timeout;
    }

    public ExecutionResult executeFullBackup() {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        snapshots.validateForBackupTimeout(timeout);
        return executeFullBackupAs(actorId());
    }

    /**
     * Invoked only by the package-local scheduled worker. The configured service actor must
     * be active and hold the same database-backed MODEL_MANAGE permission as an interactive user.
     */
    ExecutionResult executeScheduledFullBackup() {
        snapshots.validateForBackupTimeout(timeout);
        if (scheduledActorUsername == null || scheduledActorUsername.isBlank()) {
            throw new IllegalStateException("自动备份已启用，但未配置 DUNO_BACKUP_SCHEDULED_ACTOR_USERNAME");
        }
        List<Long> actors = jdbc.query("""
                SELECT u.id
                  FROM duno_user u
                 WHERE u.username = ? AND u.status = 'ACTIVE'
                   AND EXISTS (
                       SELECT 1
                         FROM duno_user_role ur
                         JOIN duno_role r ON r.id = ur.role_id AND r.status = 'ACTIVE'
                         JOIN duno_role_permission rp ON rp.role_id = r.id
                         JOIN duno_permission p ON p.id = rp.permission_id
                        WHERE ur.user_id = u.id
                          AND p.permission_code = ?
                   )
                """, (rs, rowNum) -> rs.getLong(1),
                scheduledActorUsername, PermissionCodes.Developer.MODEL_MANAGE);
        if (actors.isEmpty()) {
            throw new IllegalStateException("自动备份服务账户不存在、已停用或缺少备份管理权限");
        }
        return executeFullBackupAs(actors.get(0));
    }

    private ExecutionResult executeFullBackupAs(long actor) {
        if (storageRoot == null || storageRoot.isBlank())
            throw new IllegalStateException("尚未配置 DUNO_BACKUP_LOCAL_STORAGE_ROOT");
        if (maxBytes < 1 || timeout == null || timeout.isZero() || timeout.isNegative())
            throw new IllegalStateException("备份大小或执行超时配置无效");
        long executionId = jdbc.queryForObject("""
                INSERT INTO duno_backup_execution (status, started_by)
                VALUES ('RUNNING', ?) RETURNING id
                """, Long.class, actor);
        Path temporary = null;
        Path errorLog = null;
        Path stored = null;
        PostgresBackupSnapshotService.SnapshotSession snapshotSession = null;
        boolean artifactRegistered = false;
        Process process = null;
        ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "duno-backup-heartbeat-" + executionId);
            thread.setDaemon(true);
            return thread;
        });
        heartbeat.scheduleWithFixedDelay(() -> refreshHeartbeat(executionId), 10, 10, TimeUnit.SECONDS);
        try {
            updateProgress(executionId, "PREPARING");
            Path root = Path.of(storageRoot).toRealPath();
            if (!Files.isDirectory(root)) throw new IllegalStateException("备份存储根目录不可用");
            temporary = Files.createTempFile(root, ".duno-pg-dump-", ".part");
            errorLog = Files.createTempFile(root, ".duno-pg-dump-", ".stderr");
            URI database = parseDatabaseUri(databaseUrl);
            updateProgress(executionId, "SNAPSHOTTING");
            snapshotSession = snapshots.capture(backupApplicationName(executionId));
            var command = new java.util.ArrayList<String>();
            command.add(pgDumpPath);
            command.add("--no-password");
            command.add("--format=custom");
            command.add("--snapshot=" + snapshotSession.snapshotId());
            command.add("--no-owner");
            command.add("--no-privileges");
            command.add("--file=" + temporary);
            command.add("--host=" + database.getHost());
            command.add("--port=" + (database.getPort() < 0 ? "5432" : database.getPort()));
            command.add("--username=" + databaseUsername);
            command.add("--dbname=" + database.getPath().substring(1));
            ProcessBuilder builder = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(errorLog.toFile());
            // Do not inherit arbitrary PG* variables or process options from the application environment.
            String pathEnvironment = builder.environment().get("PATH");
            String systemRoot = builder.environment().get("SystemRoot");
            builder.environment().clear();
            if (pathEnvironment != null) builder.environment().put("PATH", pathEnvironment);
            if (systemRoot != null) builder.environment().put("SystemRoot", systemRoot);
            builder.environment().put("PGPASSWORD", databasePassword == null ? "" : databasePassword);
            builder.environment().put("PGCONNECT_TIMEOUT", "15");
            builder.environment().put("PGAPPNAME", backupApplicationName(executionId));
            process = builder.start();
            updateProgress(executionId, "DUMPING");
            Instant deadline = Instant.now().plus(timeout);
            Instant nextSnapshotNotice = Instant.now().plusSeconds(60);
            Instant nextHeartbeat = Instant.now().plusSeconds(10);
            while (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
                if (!Instant.now().isBefore(nextHeartbeat)) {
                    updateProgress(executionId, "DUMPING");
                    nextHeartbeat = Instant.now().plusSeconds(10);
                }
                if (Files.size(temporary) > maxBytes) {
                    terminate(process);
                    throw new IllegalStateException("备份文件超过配置的最大大小");
                }
                if (Instant.now().isAfter(deadline)) {
                    terminate(process);
                    throw new IllegalStateException("pg_dump 执行超时");
                }
                if (snapshotSession != null && !Instant.now().isBefore(nextSnapshotNotice)) {
                    LOGGER.log(System.Logger.Level.INFO,
                            "PostgreSQL backup exported snapshot remains open; executionId={0}, snapshotAgeSeconds={1}",
                            executionId, snapshotSession.age().toSeconds());
                    nextSnapshotNotice = Instant.now().plusSeconds(60);
                }
            }
            if (process.exitValue() != 0) throw new IllegalStateException("pg_dump 执行失败，请检查数据库连接和服务端工具版本");
            updateProgress(executionId, "FINALIZING");
            long size = Files.size(temporary);
            if (size < 1 || size > maxBytes) throw new IllegalStateException("pg_dump 输出文件大小无效");
            BackupArtifactVerificationService.FileDigest digest =
                    BackupArtifactVerificationService.digest(temporary);
            String filename = UUID.randomUUID() + ".dump";
            stored = root.resolve(filename);
            try {
                Files.move(temporary, stored, StandardCopyOption.ATOMIC_MOVE);
                temporary = null;
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw new IllegalStateException("备份存储不支持原子文件提交", unsupported);
            }
            BackupArtifactService.BackupArtifact artifact = artifacts.register(
                    "local://" + filename, digest.sha256(), digest.sizeBytes(), "FULL",
                    snapshotSession.manifestJson());
            artifactRegistered = true;
            int completed = jdbc.update("""
                    UPDATE duno_backup_execution SET status = 'SUCCEEDED', progress_stage = 'COMPLETED',
                        backup_artifact_id = ?, completed_at = CURRENT_TIMESTAMP,
                        last_heartbeat_at = CURRENT_TIMESTAMP,
                        duration_ms = GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (CURRENT_TIMESTAMP - started_at)) * 1000)::BIGINT),
                        detail = 'pg_dump completed successfully'
                    WHERE id = ? AND status = 'RUNNING'
                    """, artifact.id(), executionId);
            if (completed != 1) {
                throw new IllegalStateException("备份执行记录已被其他流程终结，拒绝报告成功");
            }
            return new ExecutionResult(executionId, "SUCCEEDED", artifact, Instant.now());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            fail(executionId, "备份执行被中断");
            throw new IllegalStateException("备份执行被中断", interrupted);
        } catch (IOException | NoSuchAlgorithmException | java.sql.SQLException failure) {
            fail(executionId, "备份文件无法安全写入或计算摘要");
            throw new IllegalStateException("备份执行失败，请检查存储目录和 pg_dump 配置", failure);
        } catch (RuntimeException failure) {
            fail(executionId, safeDetail(failure));
            throw failure;
        } finally {
            heartbeat.shutdownNow();
            if (process != null && process.isAlive()) terminate(process);
            deleteQuietly(temporary);
            deleteQuietly(errorLog);
            if (snapshotSession != null) {
                try { snapshotSession.close(); } catch (java.sql.SQLException ignored) { }
            }
            if (stored != null && !artifactRegistered) deleteQuietly(stored);
        }
    }

    private void fail(long executionId, String detail) {
        jdbc.update("""
                UPDATE duno_backup_execution SET status = 'FAILED', progress_stage = 'FAILED',
                    completed_at = CURRENT_TIMESTAMP, last_heartbeat_at = CURRENT_TIMESTAMP,
                    duration_ms = GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (CURRENT_TIMESTAMP - started_at)) * 1000)::BIGINT),
                    detail = ?
                WHERE id = ? AND status = 'RUNNING'
                """, detail, executionId);
    }



    /**
     * Reclaims only stale executions whose pg_dump connection is no longer visible.
     * Snapshot capture and pg_dump use the same execution-specific application_name.
     * The shared legacy name is also checked during rolling upgrades from older instances.
     */
    public int reconcileAbandonedExecutions() {
        long staleAfterMillis = staleAfterMillis();
        List<Long> staleIds = jdbc.query("""
            SELECT id
              FROM duno_backup_execution
             WHERE status = 'RUNNING'
               AND last_heartbeat_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 millisecond')
             ORDER BY id
            """, (rs, row) -> rs.getLong(1), staleAfterMillis);
        int recovered = 0;
        for (Long executionId : staleIds) {
            boolean active;
            try {
                active = hasActiveBackupConnection(backupApplicationName(executionId));
            } catch (Exception unavailable) {
                throw new IllegalStateException(
                        "无法确认历史备份进程是否仍在运行；为避免误终止备份，暂不回收遗留任务");
            }
            if (!active) {
                recovered += jdbc.update("""
                    UPDATE duno_backup_execution
                       SET status = 'FAILED', progress_stage = 'FAILED',
                           completed_at = CURRENT_TIMESTAMP, last_heartbeat_at = CURRENT_TIMESTAMP,
                           duration_ms = GREATEST(0, FLOOR(EXTRACT(EPOCH FROM
                               (CURRENT_TIMESTAMP - started_at)) * 1000)::BIGINT),
                           detail = '备份任务超过超时与宽限期限，且未发现对应 PostgreSQL 活动连接；已回收遗留执行状态'
                     WHERE id = ? AND status = 'RUNNING'
                       AND last_heartbeat_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 millisecond')
                    """, executionId, staleAfterMillis);
            }
        }
        return recovered;
    }

    private boolean hasActiveBackupConnection(String applicationName) {
        Boolean active = jdbc.queryForObject("""
            SELECT
                EXISTS (SELECT 1 FROM pg_stat_activity
                         WHERE application_name = ? AND datname = current_database())
                OR
                -- Compatibility guard for snapshot sessions opened by pre-upgrade instances.
                EXISTS (SELECT 1 FROM pg_stat_activity
                         WHERE application_name = 'duno-backup-snapshot'
                           AND datname = current_database())
            """, Boolean.class, applicationName);
        if (active == null) throw new IllegalStateException("PostgreSQL activity inspection returned no result");
        return active;
    }

    private void refreshHeartbeat(long executionId) {
        try {
            int updated = jdbc.update("""
                UPDATE duno_backup_execution
                   SET last_heartbeat_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND status = 'RUNNING'
                """, executionId);
            if (updated == 0) {
                LOGGER.log(System.Logger.Level.DEBUG,
                        "Backup heartbeat stopped because execution is no longer RUNNING; executionId={0}",
                        executionId);
            }
        } catch (RuntimeException unavailable) {
            LOGGER.log(System.Logger.Level.WARNING,
                    "Could not refresh PostgreSQL backup execution heartbeat; executionId={0}", executionId);
        }
    }

    private long staleAfterMillis() {
        if (timeout == null || timeout.isZero() || timeout.isNegative())
            throw new IllegalStateException("DUNO_BACKUP_EXECUTION_TIMEOUT must be positive for reconciliation");
        try {
            return timeout.plus(Duration.ofMinutes(5)).toMillis();
        } catch (ArithmeticException overflow) {
            throw new IllegalStateException("DUNO_BACKUP_EXECUTION_TIMEOUT is too large for reconciliation", overflow);
        }
    }

    static String backupApplicationName(long executionId) {
        if (executionId < 1) throw new IllegalArgumentException("备份执行 ID 无效");
        return "duno-backup-" + executionId;
    }

    private void updateProgress(long executionId, String stage) {
        int updated = jdbc.update("""
            UPDATE duno_backup_execution
               SET progress_stage = ?, last_heartbeat_at = CURRENT_TIMESTAMP
             WHERE id = ? AND status = 'RUNNING'
            """, stage, executionId);
        if (updated != 1) {
            throw new IllegalStateException("备份执行记录已不处于运行状态，已停止继续推进");
        }
    }

    private static String safeDetail(RuntimeException failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) return "备份执行失败";
        if (message.contains("password") || message.contains("jdbc:") || message.contains("PGPASSWORD"))
            return "备份执行失败；敏感连接信息已隐藏";
        return message.length() > 300 ? message.substring(0, 300) : message;
    }

    private static URI parseDatabaseUri(String jdbcUrl) {
        if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:postgresql://"))
            throw new IllegalStateException("仅支持 jdbc:postgresql:// 数据库连接地址");
        URI uri = URI.create(jdbcUrl.substring(5));
        if (uri.getHost() == null || uri.getPath() == null || uri.getPath().length() < 2
                || uri.getUserInfo() != null || uri.getQuery() != null)
            throw new IllegalStateException("PostgreSQL JDBC 地址必须包含主机和数据库名，且连接参数应通过受控配置提供");
        return uri;
    }

    private static void terminate(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try { process.waitFor(5, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) return;
        try { Files.deleteIfExists(path); } catch (IOException ignored) { }
    }

    private long actorId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated()
                || auth.getName() == null || auth.getName().isBlank() || "anonymousUser".equals(auth.getName()))
            throw new IdentityAccessDeniedException("需要有效的登录身份");
        try {
            Long id = jdbc.queryForObject("SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                    Long.class, auth.getName());
            if (id == null) throw new IdentityAccessDeniedException("当前操作者账户不可用");
            return id;
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("当前操作者账户不可用");
        }
    }


    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public java.util.List<ExecutionHistory> listExecutions(int limit) {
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
                SELECT e.id, e.status, e.backup_artifact_id, e.started_by, e.started_at, e.completed_at, e.detail,
                       e.progress_stage, e.last_heartbeat_at, e.duration_ms,
                       CASE WHEN e.status = 'RUNNING' THEN GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (CURRENT_TIMESTAMP - e.last_heartbeat_at)) * 1000)::BIGINT) ELSE NULL END AS heartbeat_age_ms
                  FROM duno_backup_execution e
                  JOIN duno_user actor_user ON actor_user.id = e.started_by
                 WHERE (? = TRUE OR e.started_by = ?
                        OR (? = TRUE AND actor_user.department_id = ?)
                        OR (? = TRUE AND actor_user.department_id IN (SELECT id FROM actor_department_tree)))
                 ORDER BY e.id DESC
                 LIMIT ?
                """, (rs, rowNum) -> {
                    long artifactId = rs.getLong("backup_artifact_id");
                    Long artifact = rs.wasNull() ? null : artifactId;
                    java.sql.Timestamp completed = rs.getTimestamp("completed_at");
                    return new ExecutionHistory(rs.getLong("id"), rs.getString("status"), artifact,
                            rs.getLong("started_by"), rs.getTimestamp("started_at").toInstant(),
                            completed == null ? null : completed.toInstant(), rs.getString("detail"),
                            rs.getString("progress_stage"), rs.getTimestamp("last_heartbeat_at").toInstant(),
                            (Long) rs.getObject("duration_ms"), (Long) rs.getObject("heartbeat_age_ms"));
                }, limit);
    }

    public record ExecutionHistory(long executionId, String status, Long backupArtifactId,
                                   long startedBy, Instant startedAt, Instant completedAt, String detail,
                                   String progressStage, Instant lastHeartbeatAt, Long durationMs, Long heartbeatAgeMs) { }

    public record ExecutionResult(long executionId, String status,
                                  BackupArtifactService.BackupArtifact artifact, Instant completedAt) { }
}