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

    public BackupStorageCapacityScheduler(BackupStorageCapacityService capacity) {
        this.capacity = capacity;
    }

    @Scheduled(
            fixedDelayString = "${duno.backup.storage-sample-interval-ms:900000}",
            initialDelayString = "${duno.backup.storage-sample-initial-delay-ms:60000}"
    )
    public void sample() {
        try {
            BackupStorageCapacityService.StorageCapacity result = capacity.recordSample();
            if (!"HEALTHY".equals(result.status())) {
                log.warn("Backup storage capacity sample status={}", result.status());
            }
        } catch (RuntimeException failure) {
            log.warn("Could not record backup storage capacity sample; next scheduled sample will retry", failure);
        }
    }
}
