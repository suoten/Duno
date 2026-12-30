package io.duno.server.developer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.sql.ResultSet;

/**
 * Optional cron-driven full backup worker. A PostgreSQL session advisory lock
 * prevents duplicate runs when several Duno instances share the same database.
 */
@Component
public class PostgresBackupScheduleScheduler {
    private static final Logger log = LoggerFactory.getLogger(PostgresBackupScheduleScheduler.class);
    private static final long SCHEDULE_LOCK_ID = 730204L;

    private final JdbcTemplate jdbc;
    private final PostgresBackupExecutionService backupExecution;
    private final BackupOperationalAlertService alerts;

    public PostgresBackupScheduleScheduler(JdbcTemplate jdbc,
            PostgresBackupExecutionService backupExecution, BackupOperationalAlertService alerts) {
        this.jdbc = jdbc;
        this.backupExecution = backupExecution;
        this.alerts = alerts;
    }

    @Scheduled(cron = "${duno.backup.schedule-cron:-}")
    public void runScheduledBackup() {
        try {
            PostgresBackupExecutionService.ExecutionResult result =
                    jdbc.execute((ConnectionCallback<PostgresBackupExecutionService.ExecutionResult>) connection -> {
                        boolean locked;
                        try (PreparedStatement statement =
                                     connection.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
                            statement.setLong(1, SCHEDULE_LOCK_ID);
                            try (ResultSet rows = statement.executeQuery()) {
                                if (!rows.next()) throw new java.sql.SQLException("Could not acquire backup schedule lock");
                                locked = rows.getBoolean(1);
                            }
                        }
                        if (!locked) return null;
                        try {
                            return backupExecution.executeScheduledFullBackup();
                        } finally {
                            try (PreparedStatement statement =
                                         connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
                                statement.setLong(1, SCHEDULE_LOCK_ID);
                                try (ResultSet ignored = statement.executeQuery()) {
                                    if (!ignored.next()) {
                                        throw new java.sql.SQLException("Could not release backup schedule lock");
                                    }
                                }
                            }
                        }
                    });
            if (result == null) {
                log.info("Skipped scheduled PostgreSQL backup because another Duno instance owns the schedule lock");
                return;
            }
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
