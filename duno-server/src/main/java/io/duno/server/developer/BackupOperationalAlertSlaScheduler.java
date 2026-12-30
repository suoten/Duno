package io.duno.server.developer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs the backup operational-alert SLA escalation loop. */
@Component
public class BackupOperationalAlertSlaScheduler {
    private static final Logger log = LoggerFactory.getLogger(BackupOperationalAlertSlaScheduler.class);
    private final BackupOperationalAlertSlaService sla;

    public BackupOperationalAlertSlaScheduler(BackupOperationalAlertSlaService sla) {
        this.sla = sla;
    }

    @Scheduled(
            fixedDelayString = "${duno.backup.alert.sla.reconciliation-interval-ms:60000}",
            initialDelayString = "${duno.backup.alert.sla.reconciliation-initial-delay-ms:45000}"
    )
    public void escalateOverdueAlerts() {
        try {
            int escalated = sla.escalateOverdueAlerts();
            if (escalated > 0) {
                log.warn("Backup operational alert SLA escalated {} overdue alert(s)", escalated);
            }
        } catch (RuntimeException failure) {
            // A failed cycle must not stop later scheduled retries. No alert row is changed
            // unless its escalation evidence is committed in the same transaction.
            log.error("Backup operational alert SLA reconciliation failed; next cycle will retry", failure);
        }
    }
}
