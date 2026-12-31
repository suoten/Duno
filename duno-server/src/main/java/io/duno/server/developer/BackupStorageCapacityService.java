package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/**
 * Read-only view of the filesystem containing the configured backup root and the
 * database's registered local backup manifests. Filesystem capacity is mount-wide,
 * not a measurement of bytes owned exclusively by Duno.
 */
@Service
public class BackupStorageCapacityService {
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;
    private final String storageRoot;
    private final long minimumFreeBytes;
    private final int lowSpaceThresholdPercent;

    public BackupStorageCapacityService(JdbcTemplate jdbc,
            PermissionAuthorizationService authorization, UserDataScopeService dataScopes,
            @Value("${duno.backup.local-storage-root:}") String storageRoot,
            @Value("${duno.backup.storage-minimum-free-bytes:0}") long minimumFreeBytes,
            @Value("${duno.backup.storage-low-space-threshold-percent:15}") int lowSpaceThresholdPercent) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
        this.storageRoot = storageRoot;
        this.minimumFreeBytes = minimumFreeBytes;
        this.lowSpaceThresholdPercent = lowSpaceThresholdPercent;
    }

    @Transactional(readOnly = true)
    public StorageCapacity inspect() {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        requireAllScope();
        return measure();
    }

    public StorageCapacity measure() {
        if (minimumFreeBytes < 0 || lowSpaceThresholdPercent < 1 || lowSpaceThresholdPercent > 99) {
            throw new IllegalStateException("DUNO_BACKUP_STORAGE capacity threshold configuration is invalid");
        }

        List<ArtifactStatusUsage> statusUsage = jdbc.query("""
            SELECT status, COUNT(*) AS artifact_count, COALESCE(SUM(size_bytes), 0) AS total_size_bytes
              FROM duno_backup_artifact
             WHERE storage_reference LIKE 'local://%'
             GROUP BY status ORDER BY status
            """, (rs, rowNum) -> new ArtifactStatusUsage(
                rs.getString("status"), rs.getLong("artifact_count"), rs.getLong("total_size_bytes")));

        long registeredCount = statusUsage.stream().mapToLong(ArtifactStatusUsage::artifactCount).sum();
        long registeredBytes = statusUsage.stream().mapToLong(ArtifactStatusUsage::totalSizeBytes).sum();
        long attestedCount = statusUsage.stream().filter(row -> "ATTESTED".equals(row.status()))
                .mapToLong(ArtifactStatusUsage::artifactCount).sum();
        long attestedBytes = statusUsage.stream().filter(row -> "ATTESTED".equals(row.status()))
                .mapToLong(ArtifactStatusUsage::totalSizeBytes).sum();

        if (storageRoot == null || storageRoot.isBlank()) {
            return unavailable("UNCONFIGURED", registeredCount, registeredBytes, attestedCount, attestedBytes,
                    statusUsage, "尚未配置本地备份存储根目录；数据库清单统计仍然可用。");
        }

        try {
            Path root = Path.of(storageRoot).toRealPath();
            if (!Files.isDirectory(root)) {
                return unavailable("STORAGE_UNAVAILABLE", registeredCount, registeredBytes,
                        attestedCount, attestedBytes, statusUsage, "配置的备份存储根目录不可用或不是目录。");
            }
            var fileStore = Files.getFileStore(root);
            long total = Math.max(0, fileStore.getTotalSpace());
            long usable = Math.max(0, fileStore.getUsableSpace());
            long used = Math.max(0, total - Math.min(total, usable));
            int freePercent = total == 0 ? 0 : (int) Math.min(100, (usable * 100.0) / total);
            String status = usable <= minimumFreeBytes || freePercent <= lowSpaceThresholdPercent
                    ? "LOW_SPACE" : "HEALTHY";
            String note = "文件系统容量为备份根目录所在挂载卷的整体容量，并非 Duno 独占容量；注册文件字节数来自数据库清单，不代表文件均存在或可读取。";
            return new StorageCapacity(true, status, total, usable, used, freePercent,
                    minimumFreeBytes, lowSpaceThresholdPercent, registeredCount, registeredBytes,
                    attestedCount, attestedBytes, statusUsage, Instant.now(), note);
        } catch (IOException | RuntimeException unavailable) {
            return unavailable("STORAGE_UNAVAILABLE", registeredCount, registeredBytes,
                    attestedCount, attestedBytes, statusUsage,
                    "无法读取备份存储根目录所在文件系统的容量信息；请检查挂载状态和目录权限。");
        }
    }

    @Transactional
    public StorageCapacity recordSample() {
        StorageCapacity capacity = measure();
        jdbc.update("""
            INSERT INTO duno_backup_storage_capacity_sample
                (status, filesystem_total_bytes, filesystem_usable_bytes, filesystem_used_bytes,
                 filesystem_free_percent, registered_local_artifacts, registered_local_bytes,
                 attested_local_artifacts, attested_local_bytes, measured_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, capacity.status(), capacity.filesystemTotalBytes(), capacity.filesystemUsableBytes(),
                capacity.filesystemUsedBytes(), capacity.filesystemFreePercent(),
                capacity.registeredLocalArtifacts(), capacity.registeredLocalBytes(),
                capacity.attestedLocalArtifacts(), capacity.attestedLocalBytes(),
                Timestamp.from(capacity.measuredAt()));
        jdbc.update("""
            DELETE FROM duno_backup_storage_capacity_sample
             WHERE measured_at < CURRENT_TIMESTAMP - INTERVAL '90 days'
            """);
        return capacity;
    }

    @Transactional(readOnly = true)
    public List<CapacitySample> history(int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        requireAllScope();
        if (limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("limit 必须在1到1000之间");
        }
        return jdbc.query("""
            SELECT id, status, filesystem_total_bytes, filesystem_usable_bytes,
                   filesystem_used_bytes, filesystem_free_percent,
                   registered_local_artifacts, registered_local_bytes,
                   attested_local_artifacts, attested_local_bytes, measured_at
              FROM duno_backup_storage_capacity_sample
             ORDER BY measured_at DESC, id DESC LIMIT ?
            """, (rs, rowNum) -> new CapacitySample(rs.getLong("id"), rs.getString("status"),
                rs.getLong("filesystem_total_bytes"), rs.getLong("filesystem_usable_bytes"),
                rs.getLong("filesystem_used_bytes"), rs.getInt("filesystem_free_percent"),
                rs.getLong("registered_local_artifacts"), rs.getLong("registered_local_bytes"),
                rs.getLong("attested_local_artifacts"), rs.getLong("attested_local_bytes"),
                rs.getTimestamp("measured_at").toInstant()), limit);
    }

    private void requireAllScope() {
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        if (scope == null || !scope.all()) {
            throw new IdentityAccessDeniedException("备份存储容量是全平台运维聚合，仅允许 ALL 数据范围账户查看");
        }
    }

    private StorageCapacity unavailable(String status, long registeredCount, long registeredBytes,
            long attestedCount, long attestedBytes, List<ArtifactStatusUsage> usage, String note) {
        return new StorageCapacity(storageRoot != null && !storageRoot.isBlank(), status,
                0, 0, 0, 0, minimumFreeBytes, lowSpaceThresholdPercent,
                registeredCount, registeredBytes, attestedCount, attestedBytes,
                usage, Instant.now(), note);
    }

    public record ArtifactStatusUsage(String status, long artifactCount, long totalSizeBytes) { }

    public record CapacitySample(long id, String status, long filesystemTotalBytes,
            long filesystemUsableBytes, long filesystemUsedBytes, int filesystemFreePercent,
            long registeredLocalArtifacts, long registeredLocalBytes,
            long attestedLocalArtifacts, long attestedLocalBytes, Instant measuredAt) { }

    public record StorageCapacity(boolean configured, String status,
            long filesystemTotalBytes, long filesystemUsableBytes, long filesystemUsedBytes,
            int filesystemFreePercent, long minimumFreeBytes, int lowSpaceThresholdPercent,
            long registeredLocalArtifacts, long registeredLocalBytes,
            long attestedLocalArtifacts, long attestedLocalBytes,
            List<ArtifactStatusUsage> artifactStatusUsage, Instant measuredAt, String scopeNote) { }
}
