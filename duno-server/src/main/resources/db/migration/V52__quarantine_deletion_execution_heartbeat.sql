-- Heartbeat and bounded reconciliation for interrupted physical deletion attempts.
ALTER TABLE duno_backup_quarantine_deletion_execution
    ADD COLUMN last_heartbeat_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;
UPDATE duno_backup_quarantine_deletion_execution
   SET last_heartbeat_at = COALESCE(completed_at, started_at);
CREATE INDEX idx_duno_quarantine_delete_execution_stale
    ON duno_backup_quarantine_deletion_execution(last_heartbeat_at)
    WHERE status = 'PREPARING';
