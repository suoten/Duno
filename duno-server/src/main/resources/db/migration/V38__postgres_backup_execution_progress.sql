ALTER TABLE duno_backup_execution
    ADD COLUMN progress_stage VARCHAR(16) NOT NULL DEFAULT 'PREPARING',
    ADD COLUMN last_heartbeat_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ADD COLUMN duration_ms BIGINT;

UPDATE duno_backup_execution
   SET progress_stage = CASE status
       WHEN 'SUCCEEDED' THEN 'COMPLETED'
       WHEN 'FAILED' THEN 'FAILED'
       ELSE 'PREPARING'
   END,
       last_heartbeat_at = COALESCE(completed_at, started_at),
       duration_ms = CASE WHEN completed_at IS NULL THEN NULL
           ELSE GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (completed_at - started_at)) * 1000)::BIGINT)
       END;

ALTER TABLE duno_backup_execution
    ADD CONSTRAINT ck_duno_backup_execution_progress_stage
        CHECK (progress_stage IN ('PREPARING', 'SNAPSHOTTING', 'DUMPING', 'FINALIZING', 'COMPLETED', 'FAILED')),
    ADD CONSTRAINT ck_duno_backup_execution_progress_terminal
        CHECK (
            (status = 'RUNNING' AND progress_stage IN ('PREPARING', 'SNAPSHOTTING', 'DUMPING', 'FINALIZING'))
            OR (status = 'SUCCEEDED' AND progress_stage = 'COMPLETED')
            OR (status = 'FAILED' AND progress_stage = 'FAILED')
        ),
    ADD CONSTRAINT ck_duno_backup_execution_duration
        CHECK (duration_ms IS NULL OR duration_ms >= 0);

CREATE INDEX idx_duno_backup_execution_running_heartbeat
    ON duno_backup_execution (last_heartbeat_at)
    WHERE status = 'RUNNING';
