package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
public class BackupArchiveInspectionService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;
    private final String storageRoot;
    private final String pgRestorePath;
    private final long maxOutputBytes;
    private final Duration timeout;

    public BackupArchiveInspectionService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
            UserDataScopeService dataScopes, @Value("${duno.backup.local-storage-root:}") String storageRoot,
            @Value("${duno.backup.pg-restore-path:pg_restore}") String pgRestorePath,
            @Value("${duno.backup.upload-max-bytes:10737418240}") long maxOutputBytes,
            @Value("${duno.backup.inspection-timeout:PT2M}") Duration timeout) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
        this.storageRoot = storageRoot;
        this.pgRestorePath = pgRestorePath;
        this.maxOutputBytes = maxOutputBytes;
        this.timeout = timeout;
    }

    public Inspection inspect(long artifactId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (artifactId < 1) throw new IllegalArgumentException("备份记录 ID 无效");
        if (storageRoot == null || storageRoot.isBlank())
            throw new IllegalStateException("尚未配置 DUNO_BACKUP_LOCAL_STORAGE_ROOT");
        if (maxOutputBytes < 1 || timeout == null || timeout.isNegative() || timeout.isZero())
            throw new IllegalStateException("归档检查限制配置无效");
        long actor = actorId();
        Artifact artifact = loadArtifact(artifactId);
        dataScopes.requireUserWithinCurrentScope(artifact.createdBy());
        Path listing = null;
        Path errors = null;
        String status = "UNAVAILABLE";
        String detail = "无法执行 PostgreSQL 归档检查";
        Long entries = null;
        boolean timedOut = false;
        boolean outputTooLarge = false;
        try {
            Path root = Path.of(storageRoot).toRealPath();
            if (!artifact.reference().startsWith("local://"))
                throw new IllegalArgumentException("归档检查仅支持 local:// 存储引用");
            Path archive = BackupArtifactVerificationService.resolveTarget(root,
                    artifact.reference().substring("local://".length()));
            listing = Files.createTempFile("duno-pg-restore-list-", ".txt");
            errors = Files.createTempFile("duno-pg-restore-errors-", ".log");
            List<String> command = new ArrayList<>();
            command.add(pgRestorePath);
            command.add("--list");
            command.add("--file=" + listing);
            command.add(archive.toString());
            ProcessBuilder builder = new ProcessBuilder(command).redirectError(errors.toFile());
            String path = builder.environment().get("PATH");
            String systemRoot = builder.environment().get("SystemRoot");
            builder.environment().clear();
            if (path != null) builder.environment().put("PATH", path);
            if (systemRoot != null) builder.environment().put("SystemRoot", systemRoot);
            Process process = builder.start();
            Instant deadline = Instant.now().plus(timeout);
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                if (Files.size(listing) > maxOutputBytes) {
                    terminate(process);
                    detail = "归档目录清单超过允许大小";
                    outputTooLarge = true;
                    break;
                }
                if (Instant.now().isAfter(deadline)) {
                    terminate(process);
                    detail = "PostgreSQL 归档检查超时";
                    timedOut = true;
                    break;
                }
            }
            if (!timedOut && !outputTooLarge && !process.isAlive()) {
                if (process.exitValue() == 0) {
                    long outputSize = Files.size(listing);
                    if (outputSize < 1 || outputSize > maxOutputBytes) {
                        status = "INVALID";
                        detail = "归档目录清单为空或超过允许大小";
                    } else {
                        entries = countArchiveEntries(listing);
                        status = entries > 0 ? "ARCHIVE_VALID" : "INVALID";
                        detail = entries > 0 ? "pg_restore 成功解析归档目录清单；未执行数据库恢复"
                                : "pg_restore 未返回有效归档目录条目";
                    }
                } else {
                    status = "INVALID";
                    detail = "pg_restore 无法解析该文件；请确认文件格式及 PostgreSQL 客户端版本";
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            detail = "归档检查被中断";
        } catch (IOException | EmptyResultDataAccessException failure) {
            detail = "归档文件不可用或检查工具无法启动";
        } finally {
            deleteQuietly(listing);
            deleteQuietly(errors);
        }
        return save(artifactId, actor, status, entries, detail);
    }

    @Transactional(readOnly = true)
    public List<Inspection> list(long artifactId, int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (artifactId < 1 || limit < 1 || limit > 200)
            throw new IllegalArgumentException("备份记录 ID 或分页大小无效");
        requireArtifactWithinCurrentScope(artifactId);
        return jdbc.query("""
                SELECT id, backup_artifact_id, status, archive_entries, detail, inspected_by, inspected_at
                  FROM duno_backup_archive_inspection
                 WHERE backup_artifact_id = ? ORDER BY id DESC LIMIT ?
                """, (rs, row) -> new Inspection(rs.getLong("id"), rs.getLong("backup_artifact_id"),
                rs.getString("status"), (Long) rs.getObject("archive_entries"), rs.getString("detail"),
                rs.getLong("inspected_by"), rs.getTimestamp("inspected_at").toInstant()), artifactId, limit);
    }

    private Inspection save(long artifactId, long actor, String status, Long entries, String detail) {
        Inspection saved = jdbc.queryForObject("""
                INSERT INTO duno_backup_archive_inspection
                    (backup_artifact_id, status, archive_entries, detail, inspected_by)
                VALUES (?, ?, ?, ?, ?)
                RETURNING id, backup_artifact_id, status, archive_entries, detail, inspected_by, inspected_at
                """, (rs, row) -> new Inspection(rs.getLong("id"), rs.getLong("backup_artifact_id"),
                rs.getString("status"), (Long) rs.getObject("archive_entries"), rs.getString("detail"),
                rs.getLong("inspected_by"), rs.getTimestamp("inspected_at").toInstant()),
                artifactId, status, entries, detail, actor);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('BACKUP_ARCHIVE_INSPECTED', ?, ?, jsonb_build_object(
                    'backupArtifactId', ?, 'inspectionId', ?, 'status', ?))
                """, actor, actor, artifactId, saved.id(), status);
        return saved;
    }

    private Artifact loadArtifact(long id) {
        try {
            return jdbc.queryForObject("""
                    SELECT storage_reference, created_by FROM duno_backup_artifact WHERE id = ?
                    """, (rs, row) -> new Artifact(rs.getString("storage_reference"), rs.getLong("created_by")), id);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("备份记录不存在");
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

    static long countArchiveEntries(Path listing) throws IOException {
        try (var lines = Files.lines(listing)) {
            return lines.map(String::strip).filter(line -> !line.isEmpty() && !line.startsWith(";")).count();
        }
    }

    private static void terminate(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try { process.waitFor(5, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    private static void deleteQuietly(Path path) {
        if (path != null) try { Files.deleteIfExists(path); } catch (IOException ignored) { }
    }

    private record Artifact(String reference, long createdBy) { }
    public record Inspection(long id, long backupArtifactId, String status, Long archiveEntries,
                             String detail, long inspectedBy, Instant inspectedAt) { }
}
