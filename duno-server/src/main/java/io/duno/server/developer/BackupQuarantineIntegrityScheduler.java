package io.duno.server.developer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Periodically revalidates quarantined backup files without deleting or modifying them. */
@Component
public class BackupQuarantineIntegrityScheduler {
    private static final Logger log = LoggerFactory.getLogger(BackupQuarantineIntegrityScheduler.class);
    private final BackupQuarantineService quarantine;

    public BackupQuarantineIntegrityScheduler(BackupQuarantineService quarantine) {
        this.quarantine = quarantine;
    }

    @Scheduled(
        fixedDelayString = "${duno.backup.quarantine-integrity-interval-ms:900000}",
        initialDelayString = "${duno.backup.quarantine-integrity-initial-delay-ms:60000}"
    )
    public void verifyStaleQuarantinedFiles() {
        try {
            int checked = quarantine.verifyStaleQuarantinedFiles();
            if (checked > 0) log.info("Verified {} quarantined backup file(s)", checked);
        } catch (RuntimeException failure) {
            log.warn("Quarantined backup integrity sweep did not complete; no files were deleted", failure);
        }
    }
}
