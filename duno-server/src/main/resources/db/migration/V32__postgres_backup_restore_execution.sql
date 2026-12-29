CREATE TABLE duno_backup_restore_execution (
    id BIGSERIAL PRIMARY KEY,
    backup_artifact_id BIGINT NOT NULL REFERENCES duno_backup_artifact(id),
    status VARCHAR(16) NOT NULL,
    started_by BIGINT NOT NULL REFERENCES duno_user(id),
    started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMPTZ,
    target_database VARCHAR(63) NOT NULL,
    detail VARCHAR(500) NOT NULL DEFAULT '',
    CONSTRAINT ck_duno_backup_restore_status CHECK (status IN ('RUNNING','SUCCEEDED','FAILED')),
    CONSTRAINT ck_duno_backup_restore_times CHECK ((status='RUNNING' AND completed_at IS NULL) OR (status<>'RUNNING' AND completed_at IS NOT NULL))
);
CREATE UNIQUE INDEX uq_duno_backup_restore_single_running ON duno_backup_restore_execution ((status)) WHERE status='RUNNING';
CREATE INDEX idx_duno_backup_restore_history ON duno_backup_restore_execution (id DESC);
CREATE FUNCTION duno_guard_backup_restore_execution_mutation() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'backup restore execution records cannot be deleted' USING ERRCODE='23514';
    END IF;
    IF OLD.status <> 'RUNNING' OR NEW.id <> OLD.id OR NEW.backup_artifact_id <> OLD.backup_artifact_id
       OR NEW.started_by <> OLD.started_by OR NEW.started_at <> OLD.started_at OR NEW.target_database <> OLD.target_database THEN
        RAISE EXCEPTION 'backup restore execution identity is immutable' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_duno_backup_restore_execution_guard
    BEFORE UPDATE OR DELETE ON duno_backup_restore_execution
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_restore_execution_mutation();