package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

@Service
public class BackupArtifactStorageService {
    private final BackupArtifactService artifacts;
    private final PermissionAuthorizationService authorization;
    private final String storageRoot;
    private final long maxBytes;

    public BackupArtifactStorageService(BackupArtifactService artifacts,
            PermissionAuthorizationService authorization,
            @Value("${duno.backup.local-storage-root:}") String storageRoot,
            @Value("${duno.backup.upload-max-bytes:10737418240}") long maxBytes) {
        this.artifacts = artifacts;
        this.authorization = authorization;
        this.storageRoot = storageRoot;
        this.maxBytes = maxBytes;
    }

    public BackupArtifactService.BackupArtifact upload(MultipartFile upload, String backupKind) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (upload == null || upload.isEmpty()) throw new IllegalArgumentException("备份文件不能为空");
        if (storageRoot == null || storageRoot.isBlank()) {
            throw new IllegalStateException("尚未配置 DUNO_BACKUP_LOCAL_STORAGE_ROOT");
        }
        if (maxBytes < 1) throw new IllegalStateException("备份上传大小限制配置无效");
        if (upload.getSize() > maxBytes) throw new IllegalArgumentException("备份文件超过允许的上传大小");

        Path temporary = null;
        Path stored = null;
        try {
            Path root = Path.of(storageRoot).toRealPath();
            if (!Files.isDirectory(root)) throw new IllegalStateException("备份存储根目录不可用");
            temporary = Files.createTempFile(root, ".duno-upload-", ".part");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long total = 0;
            try (InputStream input = upload.getInputStream();
                 FileChannel output = FileChannel.open(temporary, StandardOpenOption.WRITE,
                         StandardOpenOption.TRUNCATE_EXISTING)) {
                byte[] bytes = new byte[64 * 1024];
                int count;
                while ((count = input.read(bytes)) != -1) {
                    if (count == 0) continue;
                    total = Math.addExact(total, count);
                    if (total > maxBytes) throw new IllegalArgumentException("备份文件超过允许的上传大小");
                    digest.update(bytes, 0, count);
                    ByteBuffer buffer = ByteBuffer.wrap(bytes, 0, count);
                    while (buffer.hasRemaining()) output.write(buffer);
                }
                output.force(true);
            }
            if (total == 0) throw new IllegalArgumentException("备份文件不能为空");
            String filename = UUID.randomUUID() + ".dump";
            stored = root.resolve(filename);
            try {
                Files.move(temporary, stored, StandardCopyOption.ATOMIC_MOVE);
                temporary = null;
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw new IllegalStateException("备份存储不支持原子文件提交，已拒绝非原子写入", unsupported);
            }
            String sha256 = HexFormat.of().formatHex(digest.digest());
            return artifacts.register("local://" + filename, sha256, total, backupKind);
        } catch (IOException failure) {
            throw new IllegalStateException("无法安全写入备份文件", failure);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("当前运行环境不支持 SHA-256", impossible);
        } catch (RuntimeException failure) {
            if (stored != null) {
                try { Files.deleteIfExists(stored); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); } catch (IOException ignored) { /* best-effort cleanup */ }
            }
        }
    }
}