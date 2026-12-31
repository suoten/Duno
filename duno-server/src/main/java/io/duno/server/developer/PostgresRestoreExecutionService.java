package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

@Service
public class PostgresRestoreExecutionService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;
    private final PostgresRestoreValidationService restoreValidation;
    private final String storageRoot, pgRestorePath, targetUrl, targetUsername, targetPassword;
    private final String applicationUsername, applicationPassword;
    private final Duration timeout;
    private final long maxLogBytes;

    public PostgresRestoreExecutionService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
            UserDataScopeService dataScopes, PostgresRestoreValidationService restoreValidation,
            @Value("${duno.backup.local-storage-root:}") String storageRoot,
            @Value("${duno.backup.pg-restore-path:pg_restore}") String pgRestorePath,
            @Value("${duno.backup.restore-target-url:}") String targetUrl,
            @Value("${duno.backup.restore-target-username:}") String targetUsername,
            @Value("${duno.backup.restore-target-password:}") String targetPassword,
            @Value("${spring.datasource.username:}") String applicationUsername,
            @Value("${spring.datasource.password:}") String applicationPassword,
            @Value("${duno.backup.restore-timeout:PT2H}") Duration timeout,
            @Value("${duno.backup.restore-max-log-bytes:10485760}") long maxLogBytes) {
        this.jdbc=jdbc; this.authorization=authorization; this.dataScopes=dataScopes; this.restoreValidation=restoreValidation; this.storageRoot=storageRoot;
        this.pgRestorePath=pgRestorePath; this.targetUrl=targetUrl; this.targetUsername=targetUsername;
        this.targetPassword=targetPassword; this.applicationUsername=applicationUsername;
        this.applicationPassword=applicationPassword; this.timeout=timeout; this.maxLogBytes=maxLogBytes;
    }

    public RestoreResult restore(long artifactId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (artifactId < 1) throw new IllegalArgumentException("备份记录 ID 无效");
        requireArtifactWithinCurrentScope(artifactId);
        validateConfiguration();
        long actor=actorId();
        reconcileAbandonedExecutions();
        Artifact artifact=loadEligibleArtifact(artifactId);
        long executionId;
        try {
            executionId=jdbc.queryForObject("""
                INSERT INTO duno_backup_restore_execution (backup_artifact_id, status, started_by, target_database)
                VALUES (?, 'RUNNING', ?, ?) RETURNING id
                """, Long.class, artifactId, actor, databaseName(targetUrl));
        } catch (DuplicateKeyException running) {
            throw new IllegalStateException("已有数据库恢复任务正在执行，请等待其结束");
        }
        Path errorLog=null;
        Path snapshot=null;
        Process process=null;
        ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "duno-restore-heartbeat-" + executionId);
            thread.setDaemon(true);
            return thread;
        });
        heartbeat.scheduleWithFixedDelay(() -> refreshHeartbeat(executionId), 10, 10, TimeUnit.SECONDS);
        Instant executionStartedAt = Instant.now();
        String status="FAILED";
        String detail="恢复执行失败";
        String processGuardFailure = null;
        PostgresRestoreValidationService.VerificationResult verification = null;
        try {
            updateProgress(executionId, "PREPARING");
            Path root=Path.of(storageRoot).toRealPath();
            if (!artifact.reference.startsWith("local://")) throw new IllegalArgumentException("恢复仅支持 local:// 备份对象");
            Path archive=BackupArtifactVerificationService.resolveTarget(root, artifact.reference.substring("local://".length()));
            snapshot=Files.createTempFile(root, ".duno-restore-snapshot-", ".dump");
            Files.copy(archive, snapshot, StandardCopyOption.REPLACE_EXISTING);
            BackupArtifactVerificationService.FileDigest snapshotDigest=BackupArtifactVerificationService.digest(snapshot);
            if(!artifact.sha256.equalsIgnoreCase(snapshotDigest.sha256()) || artifact.sizeBytes!=snapshotDigest.sizeBytes())
                throw new IllegalStateException("备份文件在归档检查后发生变化，快照摘要与已见证清单不一致");
            errorLog=Files.createTempFile("duno-pg-restore-", ".stderr");
            List<String> command=new ArrayList<>();
            command.add(pgRestorePath); command.add("--no-password"); command.add("--exit-on-error");
            command.add("--single-transaction"); command.add("--clean"); command.add("--if-exists");
            command.add("--no-owner"); command.add("--no-privileges");
            command.add("--host="+databaseHost(targetUrl)); command.add("--port="+databasePort(targetUrl));
            command.add("--username="+targetUsername); command.add("--dbname="+databaseName(targetUrl));
            command.add(snapshot.toString());
            ProcessBuilder builder=new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(errorLog.toFile());
            String path=builder.environment().get("PATH");
            String systemRoot=builder.environment().get("SystemRoot");
            builder.environment().clear();
            if(path!=null) builder.environment().put("PATH",path);
            if(systemRoot!=null) builder.environment().put("SystemRoot",systemRoot);
            builder.environment().put("PGPASSWORD",targetPassword);
            builder.environment().put("PGCONNECT_TIMEOUT","15");
            builder.environment().put("PGAPPNAME",restoreApplicationName(executionId));
            process=builder.start();
            updateProgress(executionId, "RESTORING");
            Instant deadline=Instant.now().plus(timeout);
            Instant nextHeartbeat = Instant.now().plusSeconds(10);
            while(!process.waitFor(250, TimeUnit.MILLISECONDS)) {
                if (Instant.now().isAfter(nextHeartbeat)) {
                    updateProgress(executionId, "RESTORING");
                    nextHeartbeat = Instant.now().plusSeconds(10);
                }
                if(Files.size(errorLog)>maxLogBytes) {
                    processGuardFailure="pg_restore 错误日志超过限制，已终止恢复";
                    terminate(process);
                    break;
                }
                if(Instant.now().isAfter(deadline)) {
                    processGuardFailure="数据库恢复执行超时，事务已终止";
                    terminate(process);
                    break;
                }
            }
            if(Files.size(errorLog)>maxLogBytes && processGuardFailure==null) {
                processGuardFailure="pg_restore 错误日志超过限制，恢复结果已拒绝接受";
            }
            if(processGuardFailure!=null) detail=processFailureDetail(processGuardFailure);
            if(!process.isAlive() && process.exitValue()==0 && processGuardFailure==null) {
                updateProgress(executionId, "VERIFYING");
                verification = restoreValidation.verify(restoreApplicationName(executionId),
                    artifact.businessSnapshotJson);
                if ("PASSED".equals(verification.status())) {
                    status="SUCCEEDED"; detail="pg_restore 已完成；恢复后数据库结构与完整性验证通过";
                } else {
                    detail="pg_restore 已执行，但恢复后验证未通过：" + verification.detail();
                }
            } else if(!process.isAlive() && process.exitValue()!=0 && processGuardFailure==null) {
                detail=processFailureDetail(null);
            }
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt(); detail="数据库恢复被中断，目标数据库事务已终止";
        } catch(IOException | NoSuchAlgorithmException failure) {
            detail="备份文件不可用或 PostgreSQL 恢复工具无法启动";
        } catch(RuntimeException failure) {
            detail=safeDetail(failure);
        } finally { heartbeat.shutdownNow(); if(process!=null && process.isAlive()) terminate(process); deleteQuietly(errorLog); deleteQuietly(snapshot); }
        String terminalStage = terminalStage(status);
        int terminalUpdated = jdbc.update("""
            UPDATE duno_backup_restore_execution
               SET status=?, progress_stage=?, completed_at=CURRENT_TIMESTAMP,
                   last_heartbeat_at=CURRENT_TIMESTAMP,
                   duration_ms=GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (CURRENT_TIMESTAMP - started_at)) * 1000)::BIGINT),
                   detail=?, verification_status=?,
                   verification_completed_at=CASE WHEN ?='NOT_RUN' THEN NULL ELSE CURRENT_TIMESTAMP END,
                   verified_table_count=?, verified_migration_version=?, verification_detail=?, verification_checks=?::jsonb
             WHERE id=? AND status='RUNNING'
            """, status, terminalStage, detail,
                verification == null ? "NOT_RUN" : verification.status(),
                verification == null ? "NOT_RUN" : verification.status(),
                verification == null ? null : verification.verifiedTableCount(),
                verification == null ? null : verification.migrationVersion(),
                verification == null ? "恢复执行阶段未到达验证步骤" : verification.detail(),
                verification == null ? "[]" : verification.checksJson(), executionId);
        if (terminalUpdated != 1) {
            throw new IllegalStateException("恢复执行记录已被其他流程终结，拒绝报告本次恢复结果");
        }
        jdbc.update("""
            INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
            VALUES (?, ?, ?, jsonb_build_object('backupArtifactId', ?, 'restoreExecutionId', ?, 'targetDatabase', ?, 'status', ?))
            """, "SUCCEEDED".equals(status) ? "BACKUP_RESTORE_EXECUTION_SUCCEEDED" : "BACKUP_RESTORE_EXECUTION_FAILED",
                actor, actor, artifactId, executionId, databaseName(targetUrl), status);
        if(!"SUCCEEDED".equals(status)) throw new IllegalStateException(detail+"（执行记录："+executionId+"）");
        return new RestoreResult(executionId, artifactId, status, databaseName(targetUrl), Instant.now(), detail,
                verification.status(), verification.verifiedTableCount(), verification.migrationVersion(), verification.detail(),
                "COMPLETED", Duration.between(executionStartedAt, Instant.now()).toMillis());
    }

    @Transactional(readOnly=true)
    public List<RestoreHistory> list(int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if(limit<1 || limit>200) throw new IllegalArgumentException("limit 必须在1到200之间");
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        return jdbc.query("""
            WITH RECURSIVE actor_department_tree(id) AS (
                SELECT id FROM duno_department WHERE id = ?
                UNION
                SELECT child.id FROM duno_department child
                JOIN actor_department_tree parent ON child.parent_id = parent.id
                WHERE child.status = 'ACTIVE'
            )
            SELECT e.id, e.backup_artifact_id, e.status, e.started_by, e.started_at, e.completed_at, e.target_database, e.detail,
                   e.progress_stage, e.last_heartbeat_at, e.duration_ms,
                   CASE WHEN e.status = 'RUNNING' THEN GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (CURRENT_TIMESTAMP - e.last_heartbeat_at)) * 1000)::BIGINT) ELSE NULL END AS heartbeat_age_ms,
                   e.verification_status, e.verification_completed_at, e.verified_table_count, e.verified_migration_version, e.verification_detail,
                   e.verification_checks::text AS verification_checks
              FROM duno_backup_restore_execution e
              JOIN duno_user actor_user ON actor_user.id = e.started_by
             WHERE (? = TRUE OR e.started_by = ?
                    OR (? = TRUE AND actor_user.department_id = ?)
                    OR (? = TRUE AND actor_user.department_id IN (SELECT id FROM actor_department_tree)))
             ORDER BY e.id DESC LIMIT ?
            """, (rs,n)->new RestoreHistory(rs.getLong("id"),rs.getLong("backup_artifact_id"),
            rs.getString("status"),rs.getLong("started_by"),rs.getTimestamp("started_at").toInstant(),
            rs.getTimestamp("completed_at")==null?null:rs.getTimestamp("completed_at").toInstant(),
            rs.getString("target_database"),rs.getString("detail"),rs.getString("progress_stage"),
            rs.getTimestamp("last_heartbeat_at").toInstant(),(Long)rs.getObject("duration_ms"),
            (Long)rs.getObject("heartbeat_age_ms"),
            rs.getString("verification_status"),
            rs.getTimestamp("verification_completed_at")==null?null:rs.getTimestamp("verification_completed_at").toInstant(),
            (Integer)rs.getObject("verified_table_count"),rs.getString("verified_migration_version"),
            rs.getString("verification_detail"), readVerificationChecks(rs)), scope.departmentId(), scope.all(),
             scope.actorId(), scope.department(), scope.departmentId(), scope.departmentTree(), limit);
    }

    /**
     * Reconcile old RUNNING rows only after the configured restore deadline plus a grace period.
     * A matching pg_stat_activity entry means the restore process is still connected and must not
     * be disturbed. If PostgreSQL cannot be queried, fail closed and keep the execution reserved.
     *
     * @return number of abandoned executions successfully transitioned to FAILED
     */
    public int reconcileAbandonedExecutions() {
        long staleAfterMillis = staleAfterMillis(timeout);
        List<Long> staleIds = jdbc.query("""
            SELECT id FROM duno_backup_restore_execution
             WHERE status='RUNNING'
               AND last_heartbeat_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 millisecond')
             ORDER BY id
            """, (rs, row) -> rs.getLong(1), staleAfterMillis);
        int recovered = 0;
        for (Long executionId : staleIds) {
            boolean active;
            try {
                active = hasActiveRestoreConnection(restoreApplicationName(executionId));
            } catch (Exception unavailable) {
                throw new IllegalStateException("无法确认历史恢复进程是否仍在运行；为避免并发恢复，暂不回收遗留任务");
            }
            if (!active) {
                recovered += jdbc.update("""
                    UPDATE duno_backup_restore_execution
                       SET status='FAILED', progress_stage='FAILED', completed_at=CURRENT_TIMESTAMP,
                           last_heartbeat_at=CURRENT_TIMESTAMP,
                           duration_ms=GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (CURRENT_TIMESTAMP - started_at)) * 1000)::BIGINT),
                           detail='恢复任务超过超时与宽限期限，且未发现对应 PostgreSQL 活动连接；已回收遗留执行状态'
                     WHERE id=? AND status='RUNNING'
                       AND last_heartbeat_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 millisecond')
                    """, executionId, staleAfterMillis);
            }
        }
        return recovered;
    }

    private void refreshHeartbeat(long executionId) {
        try {
            int updated = jdbc.update("""
                UPDATE duno_backup_restore_execution
                   SET last_heartbeat_at=CURRENT_TIMESTAMP
                 WHERE id=? AND status='RUNNING'
                """, executionId);
            if (updated == 0) {
                // The reconciliation worker or this execution already committed a terminal state.
            }
        } catch (RuntimeException unavailable) {
            System.getLogger(PostgresRestoreExecutionService.class.getName()).log(
                    System.Logger.Level.WARNING,
                    "Could not refresh PostgreSQL restore execution heartbeat; executionId={0}", executionId);
        }
    }

    static long staleAfterMillis(Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalStateException("DUNO_BACKUP_RESTORE_TIMEOUT must be positive for reconciliation");
        }
        try {
            return timeout.plus(Duration.ofMinutes(5)).toMillis();
        } catch (ArithmeticException overflow) {
            throw new IllegalStateException("DUNO_BACKUP_RESTORE_TIMEOUT is too large for reconciliation", overflow);
        }
    }

    private static JsonNode readVerificationChecks(java.sql.ResultSet rs) throws java.sql.SQLException {
        try { return JSON.readTree(rs.getString("verification_checks")); }
        catch (JsonProcessingException invalidJson) {
            throw new java.sql.SQLException("Stored restore validation evidence is not valid JSON", invalidJson);
        }
    }
    private void updateProgress(long executionId, String stage) {
        int updated = jdbc.update("""
            UPDATE duno_backup_restore_execution
               SET progress_stage=?, last_heartbeat_at=CURRENT_TIMESTAMP
             WHERE id=? AND status='RUNNING'
            """, stage, executionId);
        if (updated != 1) {
            throw new IllegalStateException("恢复执行记录已不处于运行状态，已停止继续推进");
        }
    }

    static String processFailureDetail(String guardFailureDetail) {
        if (guardFailureDetail != null && !guardFailureDetail.isBlank()) return guardFailureDetail;
        return "pg_restore 恢复失败；目标数据库事务已回滚，请检查工具日志和目标环境";
    }

    static String terminalStage(String status) {
        if ("SUCCEEDED".equals(status)) return "COMPLETED";
        if ("FAILED".equals(status)) return "FAILED";
        throw new IllegalArgumentException("恢复执行终态无效");
    }

    private boolean hasActiveRestoreConnection(String applicationName) throws java.sql.SQLException {
        java.util.Properties properties = new java.util.Properties();
        properties.setProperty("user", targetUsername);
        properties.setProperty("password", targetPassword);
        properties.setProperty("connectTimeout", "10");
        properties.setProperty("socketTimeout", "15");
        properties.setProperty("ApplicationName", "duno-restore-reconciler");
        try (java.sql.Connection connection = java.sql.DriverManager.getConnection(targetUrl, properties);
             java.sql.PreparedStatement statement = connection.prepareStatement("""
                 SELECT EXISTS (
                     SELECT 1 FROM pg_stat_activity
                      WHERE application_name = ? AND datname = ?
                 )
                 """)) {
            statement.setString(1, applicationName);
            statement.setString(2, databaseName(targetUrl));
            try (java.sql.ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) throw new java.sql.SQLException("Could not inspect PostgreSQL activity");
                return rows.getBoolean(1);
            }
        }
    }

    static String restoreApplicationName(long executionId) {
        if (executionId < 1) throw new IllegalArgumentException("恢复执行 ID 无效");
        return "duno-restore-" + executionId;
    }

    static void validateCredentialSeparation(String restoreUsername, String restorePassword,
                                             String applicationUsername, String applicationPassword) {
        if (restoreUsername == null || restoreUsername.isBlank() || restorePassword == null || restorePassword.isBlank()
                || applicationUsername == null || applicationUsername.isBlank()
                || applicationPassword == null || applicationPassword.isBlank()) {
            throw new IllegalStateException("必须配置完整的应用数据库和独立恢复数据库凭据");
        }
        if (restoreUsername.equals(applicationUsername) || restorePassword.equals(applicationPassword)) {
            throw new IllegalStateException("恢复数据库必须使用不同于应用数据库的独立用户名和密码");
        }
    }

    static void validateTargetDatabase(String name) {
        if(name==null || !name.matches("duno_restore_[a-zA-Z0-9_]{1,40}"))
            throw new IllegalArgumentException("恢复目标数据库必须使用 duno_restore_ 前缀及安全字符");
    }

    private void validateConfiguration() {
        if(storageRoot==null || storageRoot.isBlank() || targetUrl==null || targetUrl.isBlank()
                || targetUsername==null || targetUsername.isBlank() || targetPassword==null || targetPassword.isBlank())
            throw new IllegalStateException("必须单独配置备份目录及隔离恢复数据库连接凭据");
        validateCredentialSeparation(targetUsername, targetPassword, applicationUsername, applicationPassword);
        if(timeout==null || timeout.isZero() || timeout.isNegative() || maxLogBytes<1)
            throw new IllegalStateException("恢复超时或日志大小限制配置无效");
        validateTargetDatabase(databaseName(targetUrl));
    }

    private void requireArtifactWithinCurrentScope(long artifactId) {
        Long creatorId;
        try {
            creatorId = jdbc.queryForObject(
                    "SELECT created_by FROM duno_backup_artifact WHERE id = ?", Long.class, artifactId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalStateException("恢复前置条件未满足：备份记录不存在");
        }
        if (creatorId == null) {
            throw new io.duno.server.identity.IdentityAccessDeniedException(
                    "备份记录缺少有效创建者，已拒绝访问");
        }
        dataScopes.requireUserWithinCurrentScope(creatorId);
    }

    private Artifact loadEligibleArtifact(long id) {
        try { return jdbc.queryForObject("""
            SELECT a.storage_reference, a.sha256, a.size_bytes, a.business_snapshot::text AS business_snapshot
              FROM duno_backup_artifact a
             WHERE a.id=? AND a.status='ATTESTED' AND a.backup_kind='FULL'
               AND EXISTS (SELECT 1 FROM duno_backup_verification v WHERE v.backup_artifact_id=a.id AND v.status='MATCH'
                    AND v.id=(SELECT max(v2.id) FROM duno_backup_verification v2 WHERE v2.backup_artifact_id=a.id))
               AND EXISTS (SELECT 1 FROM duno_backup_archive_inspection i WHERE i.backup_artifact_id=a.id
                    AND i.status='ARCHIVE_VALID' AND i.id=(SELECT max(i2.id) FROM duno_backup_archive_inspection i2 WHERE i2.backup_artifact_id=a.id))
               AND NOT EXISTS (SELECT 1 FROM duno_backup_retention_reservation q
                    WHERE q.backup_artifact_id=a.id AND q.status='RESERVED')
            """, (rs,n)->new Artifact(rs.getString("storage_reference"),rs.getString("sha256"),
                    rs.getLong("size_bytes"), rs.getString("business_snapshot")), id);
        } catch(EmptyResultDataAccessException missing) {
            throw new IllegalStateException("恢复前置条件未满足：需要已见证的 FULL 备份、最新平台文件校验 MATCH 和最新归档检查 ARCHIVE_VALID");
        }
    }

    private long actorId() {
        Authentication auth=SecurityContextHolder.getContext().getAuthentication();
        if(auth==null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated()
                || auth.getName()==null || auth.getName().isBlank() || "anonymousUser".equals(auth.getName()))
            throw new IdentityAccessDeniedException("需要有效的登录身份");
        try {
            Long id=jdbc.queryForObject("SELECT id FROM duno_user WHERE username=? AND status='ACTIVE'",Long.class,auth.getName());
            if(id==null) throw new IdentityAccessDeniedException("当前操作者账户不可用");
            return id;
        } catch(EmptyResultDataAccessException missing) { throw new IdentityAccessDeniedException("当前操作者账户不可用"); }
    }
    private static String databaseName(String url) { return parseUrl(url).getPath().substring(1); }
    private static String databaseHost(String url) { return parseUrl(url).getHost(); }
    private static String databasePort(String url) { int port=parseUrl(url).getPort(); return Integer.toString(port<0?5432:port); }
    private static URI parseUrl(String url) {
        if(url==null || !url.startsWith("jdbc:postgresql://")) throw new IllegalStateException("隔离恢复目标必须使用 PostgreSQL JDBC URL");
        URI uri=URI.create(url.substring(5));
        if(uri.getHost()==null || uri.getPath()==null || uri.getPath().length()<2 || uri.getUserInfo()!=null || uri.getQuery()!=null || uri.getFragment()!=null)
            throw new IllegalStateException("隔离恢复目标 URL 格式无效，连接参数必须通过独立配置提供");
        return uri;
    }
    private static String safeDetail(RuntimeException failure) {
        String m=failure.getMessage(); if(m==null || m.isBlank() || m.contains("password") || m.contains("jdbc:")) return "恢复执行失败，敏感连接信息已隐藏";
        return m.length()>400?m.substring(0,400):m;
    }
    private static void terminate(Process p) { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); try{p.waitFor(5,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();} }
    private static void deleteQuietly(Path p) { if(p!=null) try{Files.deleteIfExists(p);}catch(IOException ignored){} }
    private record Artifact(String reference,String sha256,long sizeBytes,String businessSnapshotJson) {}
    public record RestoreResult(long executionId,long backupArtifactId,String status,String targetDatabase,Instant completedAt,String detail,
            String verificationStatus,int verifiedTableCount,String verifiedMigrationVersion,String verificationDetail,
            String progressStage, long durationMs) {}
    public record RestoreHistory(long executionId,long backupArtifactId,String status,long startedBy,Instant startedAt,Instant completedAt,
            String targetDatabase,String detail,String progressStage,Instant lastHeartbeatAt,Long durationMs,Long heartbeatAgeMs,
            String verificationStatus,Instant verificationCompletedAt,
            Integer verifiedTableCount,String verifiedMigrationVersion,String verificationDetail,
            JsonNode verificationChecks) {}
}