package io.duno.server.developer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class BackupRetentionEvaluationScheduler {
    private static final Logger log = LoggerFactory.getLogger(BackupRetentionEvaluationScheduler.class);
    private final BackupRetentionEvaluationService evaluations;
    private final BackupOperationalAlertService alerts;

    public BackupRetentionEvaluationScheduler(BackupRetentionEvaluationService evaluations,
            BackupOperationalAlertService alerts) {
        this.evaluations = evaluations;
        this.alerts = alerts;
    }

    @Scheduled(
            fixedDelayString = "${duno.backup.retention-evaluation-interval-ms:21600000}",
            initialDelayString = "${duno.backup.retention-evaluation-initial-delay-ms:120000}"
    )
    public void evaluate() {
        try {
            var result = evaluations.evaluate();
            alerts.resolve("BACKUP_RETENTION_EVALUATION_FAILED");
            log.info("Backup retention evaluation completed id={} databaseEligible={} fileVerified={} added={} removed={}",
                    result.id(), result.databaseEligibleCandidateCount(), result.fileVerifiedCandidateCount(),
                    result.addedCandidateIdsJson(), result.removedCandidateIdsJson());
        } catch (RuntimeException failure) {
            try {
                evaluations.recordFailure(failure);
            } catch (RuntimeException recordFailure) {
                failure.addSuppressed(recordFailure);
            }
            try {
                alerts.observe("BACKUP_RETENTION_EVALUATION_FAILED", "WARNING",
                        "备份保留策略评估失败，详细错误仅保留在服务端日志中。");
            } catch (RuntimeException alertFailure) {
                failure.addSuppressed(alertFailure);
            }
            log.warn("Backup retention evaluation failed; next scheduled cycle will retry", failure);
        }
    }
}
