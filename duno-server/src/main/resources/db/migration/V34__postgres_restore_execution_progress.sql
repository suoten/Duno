ALTER TABLE duno_backup_restore_execution
    ADD COLUMN progress_stage VARCHAR(16) NOT NULL DEFAULT 'PREPARING',
    ADD COLUMN last_heartbeat_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ADD COLUMN duration_ms BIGINT;

-- Backfill terminal rows created before progress tracking was introduced.
UPDATE duno_backup_restore_execution
   SET progress_stage = CASE WHEN status = 'SUCCEEDED' THEN 'COMPLETED' ELSE 'FAILED' END,
       last_heartbeat_at = COALESCE(completed_at, started_at),
       duration_ms = GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (completed_at - started_at)) * 1000)::BIGINT)
 WHERE status <> 'RUNNING';

ALTER TABLE duno_backup_restore_execution
    ADD CONSTRAINT ck_duno_backup_restore_progress_stage
        CHECK (progress_stage IN ('PREPARING', 'RESTORING', 'VERIFYING', 'COMPLETED', 'FAILED')),
    ADD CONSTRAINT ck_duno_backup_restore_duration
        CHECK (duration_ms IS NULL OR duration_ms >= 0),
    ADD CONSTRAINT ck_duno_backup_restore_terminal_stage
        CHECK (
            (status = 'RUNNING' AND progress_stage IN ('PREPARING', 'RESTORING', 'VERIFYING') AND duration_ms IS NULL)
            OR (status = 'SUCCEEDED' AND progress_stage = 'COMPLETED' AND duration_ms IS NOT NULL)
            OR (status = 'FAILED' AND progress_stage = 'FAILED' AND duration_ms IS NOT NULL)
        );

CREATE INDEX idx_duno_backup_restore_running_heartbeat
    ON duno_backup_restore_execution (last_heartbeat_at)
    WHERE status = 'RUNNING';
