package io.duno.server.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Retains session metadata for a bounded period for account security review,
 * then removes old expired/revoked rows in small batches.
 */
@Component
public class UserSessionRegistryMaintenance {
    private static final Logger log = LoggerFactory.getLogger(UserSessionRegistryMaintenance.class);

    private final UserSessionRegistryService sessions;
    private final int retentionDays;
    private final int batchSize;

    public UserSessionRegistryMaintenance(
            UserSessionRegistryService sessions,
            @Value("${duno.security.sessions.retention-days:90}") int retentionDays,
            @Value("${duno.security.sessions.cleanup-batch-size:500}") int batchSize) {
        this.sessions = sessions;
        this.retentionDays = retentionDays;
        this.batchSize = batchSize;
    }

    @Scheduled(
            fixedDelayString = "${duno.security.sessions.cleanup-interval-ms:86400000}",
            initialDelayString = "${duno.security.sessions.cleanup-initial-delay-ms:120000}")
    public void cleanupExpiredSessions() {
        int deleted = sessions.purgeExpired(retentionDays, batchSize);
        if (deleted > 0) {
            log.info("Removed {} expired/revoked session registry entries (retention={} days)",
                    deleted, retentionDays);
        }
    }
}
