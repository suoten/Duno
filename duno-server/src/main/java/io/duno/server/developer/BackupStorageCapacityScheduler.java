package io.duno.server.developer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Periodically stores mount-capacity and backup-manifest counters for trend analysis. */
@Component
public class BackupStorageCapacityScheduler {
    private static final Logger log = LoggerFactory.getLogger(BackupStorageCapacityScheduler.class);
    private final BackupStorageCapacityService capacity;
    private final BackupOperationalAlertService alerts;

    public BackupStorageCapacityScheduler(BackupStorageCapacityService capacity,
            BackupOperationalAlertService alerts) {
        this.capacity = capacity;
        this.alerts = alerts;
    }

    @Scheduled(
            fixedDelayString = "${duno.backup.storage-sample-interval-ms:900000}",
            initialDelayString = "${duno.backup.storage-sample-initial-delay-ms:60000}"
    )
    public void sample() {
        try {
            BackupStorageCapacityService.StorageCapacity result = capacity.recordSample();
            if ("LOW_SPACE".equals(result.status())) {
                alerts.observe("BACKUP_STORAGE_LOW_SPACE", "WARNING",
                        "备份存储剩余空间已达到配置的低空间阈值。");
            } else if ("STORAGE_UNAVAILABLE".equals(result.status())) {
                alerts.observe("BACKUP_STORAGE_UNAVAILABLE", "CRITICAL",
                        "无法读取备份存储根目录所在文件系统的容量信息。");
            } else if ("HEALTHY".equals(result.status())) {
                alerts.resolve("BACKUP_STORAGE_LOW_SPACE");
                alerts.resolve("BACKUP_STORAGE_UNAVAILABLE");
            }
            if (!"HEALTHY".equals(result.status())) {
                log.warn("Backup storage capacity sample status={}", result.status());
            }
        } catch (RuntimeException failure) {
            log.warn("Could not record backup storage capacity sample; next scheduled sample will retry", failure);
            try {
                alerts.observe("BACKUP_STORAGE_MONITOR_FAILED", "WARNING",
                        "备份存储容量采样失败，系统将在下一周期重试。");
            } catch (RuntimeException alertFailure) {
                failure.addSuppressed(alertFailure);
            }
        }
    }
}
