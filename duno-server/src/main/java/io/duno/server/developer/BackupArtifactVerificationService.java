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
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

@Service
public class BackupArtifactVerificationService {
    private static final String LOCAL_PREFIX = "local://";
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;
    private final String storageRoot;

    public BackupArtifactVerificationService(JdbcTemplate jdbc,
            PermissionAuthorizationService authorization, UserDataScopeService dataScopes,
            @Value("${duno.backup.local-storage-root:}") String storageRoot) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
        this.storageRoot = storageRoot;
    }

    @Transactional
    public Verification verify(long artifactId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (artifactId < 1) throw new IllegalArgumentException("备份记录 ID 无效");
        long actor = actorId();
        Artifact artifact = loadArtifact(artifactId);
        dataScopes.requireUserWithinCurrentScope(artifact.createdBy());
        if (storageRoot == null || storageRoot.isBlank()) {
            throw new IllegalStateException("尚未配置 DUNO_BACKUP_LOCAL_STORAGE_ROOT");
        }
        if (!artifact.reference().startsWith(LOCAL_PREFIX)) {
            throw new IllegalArgumentException("平台文件校验仅支持 local:// 存储引用");
        }

        String status;
        String observedHash = null;
        Long observedBytes = null;
        String detail;
        try {
            Path root = Path.of(storageRoot).toRealPath();
            Path target = resolveTarget(root, artifact.reference().substring(LOCAL_PREFIX.length()));
            FileDigest digest = digest(target);
            observedHash = digest.sha256();
            observedBytes = digest.sizeBytes();
            boolean match = artifact.sha256().equalsIgnoreCase(observedHash)
                    && artifact.sizeBytes() == observedBytes;
            status = match ? "MATCH" : "MISMATCH";
            detail = match ? "平台已从配置的本地存储根目录读取文件并计算 SHA-256 与大小"
                    : "平台实际读取的文件摘要或大小与登记清单不一致";
        } catch (IOException failure) {
            status = "UNAVAILABLE";
            detail = "无法读取或校验指定备份对象；请检查存储引用、文件权限和存储根目录";
        }

        Verification saved = jdbc.queryForObject("""
                INSERT INTO duno_backup_verification
                    (backup_artifact_id, status, observed_sha256, observed_size_bytes, detail, verified_by)
                VALUES (?, ?, ?, ?, ?, ?)
                RETURNING id, backup_artifact_id, status, observed_sha256,
                          observed_size_bytes, detail, verified_by, verified_at
                """, (rs, rowNum) -> new Verification(rs.getLong("id"),
                rs.getLong("backup_artifact_id"), rs.getString("status"),
                rs.getString("observed_sha256"), (Long) rs.getObject("observed_size_bytes"),
                rs.getString("detail"), rs.getLong("verified_by"),
                rs.getTimestamp("verified_at").toInstant()),
                artifactId, status, observedHash, observedBytes, detail, actor);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('BACKUP_ARTIFACT_PLATFORM_VERIFIED', ?, ?, jsonb_build_object(
                    'backupArtifactId', ?, 'verificationId', ?, 'status', ?,
                    'verificationMode', 'PLATFORM_FILE_READ'))
                """, actor, actor, artifactId, saved.id(), status);
        return saved;
    }

    private Artifact loadArtifact(long id) {
        try {
            return jdbc.queryForObject("""
                    SELECT storage_reference, sha256, size_bytes, created_by
                      FROM duno_backup_artifact WHERE id = ?
                    """, (rs, rowNum) -> new Artifact(rs.getString("storage_reference"),
                    rs.getString("sha256"), rs.getLong("size_bytes"), rs.getLong("created_by")), id);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("备份记录不存在");
        }
    }

    static Path resolveTarget(Path realRoot, String relativeReference) throws IOException {
        if (relativeReference == null || relativeReference.isBlank()) {
            throw new IllegalArgumentException("本地存储引用不能为空");
        }
        Path relative = Path.of(relativeReference);
        if (relative.isAbsolute() || relativeReference.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("本地存储引用必须是根目录内的相对路径");
        }
        Path candidate = realRoot.resolve(relative).normalize();
        if (!candidate.startsWith(realRoot)) {
            throw new IllegalArgumentException("本地存储引用不能越过配置根目录");
        }
        Path realTarget = candidate.toRealPath();
        if (!realTarget.startsWith(realRoot)) {
            throw new IllegalArgumentException("备份文件符号链接不能指向配置根目录之外");
        }
        if (!Files.isRegularFile(realTarget, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("备份对象必须是普通文件");
        }
        return realTarget;
    }

    static FileDigest digest(Path path) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", unavailable);
        }
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long initialSize = channel.size();
            ByteBuffer buffer = ByteBuffer.allocateDirect(1024 * 1024);
            long total = 0;
            while (channel.read(buffer) != -1) {
                buffer.flip();
                int count = buffer.remaining();
                buffer.limit(count);
                digest.update(buffer);
                total += count;
                buffer.clear();
            }
            if (channel.size() != initialSize || total != initialSize) {
                throw new IOException("Backup file changed while being verified");
            }
            return new FileDigest(HexFormat.of().formatHex(digest.digest()), total);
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


    @Transactional(readOnly = true)
    public java.util.List<Verification> list(long artifactId, int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (artifactId < 1 || limit < 1 || limit > 200) {
            throw new IllegalArgumentException("备份记录 ID 或分页大小无效");
        }
        requireArtifactWithinCurrentScope(artifactId);
        return jdbc.query("""
                SELECT id, backup_artifact_id, status, observed_sha256,
                       observed_size_bytes, detail, verified_by, verified_at
                  FROM duno_backup_verification
                 WHERE backup_artifact_id = ?
                 ORDER BY id DESC LIMIT ?
                """, (rs, rowNum) -> new Verification(rs.getLong("id"),
                rs.getLong("backup_artifact_id"), rs.getString("status"),
                rs.getString("observed_sha256"), (Long) rs.getObject("observed_size_bytes"),
                rs.getString("detail"), rs.getLong("verified_by"),
                rs.getTimestamp("verified_at").toInstant()), artifactId, limit);
    }

    private record Artifact(String reference, String sha256, long sizeBytes, long createdBy) { }
    record FileDigest(String sha256, long sizeBytes) { }
    public record Verification(long id, long backupArtifactId, String status, String observedSha256,
                               Long observedSizeBytes, String detail, long verifiedBy, Instant verifiedAt) { }
}
