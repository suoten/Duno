CREATE INDEX idx_duno_quarantine_delete_pending_review
    ON duno_backup_quarantine_deletion_execution(recovery_checked_at, id)
    WHERE status = 'FAILED'
      AND error_code = 'EXECUTION_INTERRUPTED'
      AND recovery_assessment IS NOT NULL;
