-- Enforce the migration task lifecycle in PostgreSQL, not only in application code.
CREATE FUNCTION duno_guard_model_migration_task_update() RETURNS trigger AS $$
BEGIN
    IF OLD.execution_enabled IS DISTINCT FROM FALSE
       OR NEW.execution_enabled IS DISTINCT FROM FALSE THEN
        RAISE EXCEPTION 'migration task SQL execution is disabled' USING ERRCODE = '55000';
    END IF;
    IF NEW.migration_record_id IS DISTINCT FROM OLD.migration_record_id
       OR NEW.model_id IS DISTINCT FROM OLD.model_id
       OR NEW.plan_sha256 IS DISTINCT FROM OLD.plan_sha256
       OR NEW.idempotency_key IS DISTINCT FROM OLD.idempotency_key
       OR NEW.created_by IS DISTINCT FROM OLD.created_by
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'migration task identity is immutable' USING ERRCODE = '55000';
    END IF;
    IF NEW.status IS DISTINCT FROM OLD.status
       AND NOT (OLD.status = 'PREPARED' AND NEW.status = 'CANCELLED') THEN
        RAISE EXCEPTION 'invalid migration task state transition' USING ERRCODE = '55000';
    END IF;
    IF NEW.status = 'CANCELLED' AND NEW.updated_at IS NOT DISTINCT FROM OLD.updated_at THEN
        NEW.updated_at := CURRENT_TIMESTAMP;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_model_migration_task_guard
    BEFORE UPDATE ON duno_data_model_migration_task
    FOR EACH ROW EXECUTE FUNCTION duno_guard_model_migration_task_update();
