package io.duno.server.developer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Optional cron-driven full backup worker. Disabled unless an operator explicitly
 * configures DUNO_BACKUP_SCHEDULE_CRON and a dedicated, permission-checked service actor.
 */
@Component
public class PostgresBackupScheduleScheduler {
    private static final Logger log = LoggerFactory.getLogger(PostgresBackupScheduleScheduler.class);

    private final PostgresBackupExecutionService backupExecution;
    private final BackupOperationalAlertService alerts;

    public PostgresBackupScheduleScheduler(PostgresBackupExecutionService backupExecution,
            BackupOperationalAlertService alerts) {
        this.backupExecution = backupExecution;
        this.alerts = alerts;
    }

    @Scheduled(cron = "${duno.backup.schedule-cron:-}")
    public void runScheduledBackup() {
        try {
            var result = backupExecution.executeScheduledFullBackup();
            alerts.resolve("BACKUP_SCHEDULED_EXECUTION_FAILED");
            log.info("Scheduled PostgreSQL full backup completed executionId={} artifactId={}",
                    result.executionId(), result.artifact().id());
        } catch (RuntimeException failure) {
            try {
                alerts.observe("BACKUP_SCHEDULED_EXECUTION_FAILED", "WARNING",
                        "定时 PostgreSQL 全量备份执行失败；详细错误仅保留在服务端日志中。");
            } catch (RuntimeException alertFailure) {
                failure.addSuppressed(alertFailure);
            }
            log.warn("Scheduled PostgreSQL full backup failed; next cron occurrence will retry", failure);
        }
    }
}
