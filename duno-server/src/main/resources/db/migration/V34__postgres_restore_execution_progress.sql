ALTER TABLE duno_backup_restore_execution
    ADD COLUMN progress_stage VARCHAR(16) NOT NULL DEFAULT 'PREPARING',
    ADD COLUMN last_heartbeat_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ADD COLUMN duration_ms BIGINT;

-- The existing append-only guard rejects changes to terminal rows. Temporarily
-- remove it while backfilling the newly introduced progress fields, then restore it.
DROP TRIGGER trg_duno_backup_restore_execution_guard ON duno_backup_restore_execution;

UPDATE duno_backup_restore_execution
   SET progress_stage = CASE WHEN status = 'SUCCEEDED' THEN 'COMPLETED' ELSE 'FAILED' END,
       last_heartbeat_at = COALESCE(completed_at, started_at),
       duration_ms = GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (completed_at - started_at)) * 1000)::BIGINT)
 WHERE status <> 'RUNNING';

CREATE TRIGGER trg_duno_backup_restore_execution_guard
    BEFORE UPDATE OR DELETE ON duno_backup_restore_execution
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_restore_execution_mutation();

-- Also complete progress metadata when an older application instance finishes a
-- restore during a rolling deployment after this migration has been applied.
CREATE FUNCTION duno_set_backup_restore_execution_progress() RETURNS trigger AS $duno$
BEGIN
    IF OLD.status = 'RUNNING' AND NEW.status <> 'RUNNING' THEN
        IF NEW.progress_stage = OLD.progress_stage THEN
            NEW.progress_stage := CASE WHEN NEW.status = 'SUCCEEDED' THEN 'COMPLETED' ELSE 'FAILED' END;
        END IF;
        NEW.last_heartbeat_at := COALESCE(NEW.completed_at, CURRENT_TIMESTAMP);
        NEW.duration_ms := COALESCE(
            NEW.duration_ms,
            GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (COALESCE(NEW.completed_at, CURRENT_TIMESTAMP) - NEW.started_at)) * 1000)::BIGINT)
        );
    END IF;
    RETURN NEW;
END;
$duno$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_restore_execution_progress
    BEFORE UPDATE ON duno_backup_restore_execution
    FOR EACH ROW EXECUTE FUNCTION duno_set_backup_restore_execution_progress();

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
