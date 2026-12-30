-- A migration task is durable only when its lifecycle event is committed with it.
-- This keeps the task row and its append-only audit trail atomic even for direct SQL clients.
CREATE FUNCTION duno_require_model_migration_task_lifecycle_event() RETURNS trigger AS $$
DECLARE
    current_status VARCHAR(24);
    task_creator BIGINT;
BEGIN
    SELECT status, created_by
      INTO current_status, task_creator
      FROM duno_data_model_migration_task
     WHERE id = NEW.id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'migration task disappeared during lifecycle validation'
            USING ERRCODE = '23503';
    END IF;

    IF current_status = 'PREPARED' THEN
        IF NOT EXISTS (
            SELECT 1
              FROM duno_data_model_migration_task_event
             WHERE task_id = NEW.id
               AND event_type = 'TASK_PREPARED'
               AND from_status IS NULL
               AND to_status = 'PREPARED'
               AND actor_user_id = task_creator
        ) THEN
            RAISE EXCEPTION 'PREPARED migration task requires its TASK_PREPARED event'
                USING ERRCODE = '23514';
        END IF;
    ELSIF current_status = 'CANCELLED' THEN
        IF NOT EXISTS (
            SELECT 1
              FROM duno_data_model_migration_task_event
             WHERE task_id = NEW.id
               AND event_type = 'TASK_PREPARED'
               AND from_status IS NULL
               AND to_status = 'PREPARED'
               AND actor_user_id = task_creator
        ) OR NOT EXISTS (
            SELECT 1
              FROM duno_data_model_migration_task_event
             WHERE task_id = NEW.id
               AND event_type = 'TASK_CANCELLED'
               AND from_status = 'PREPARED'
               AND to_status = 'CANCELLED'
        ) THEN
            RAISE EXCEPTION 'CANCELLED migration task requires its prepared and cancellation events'
                USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'migration task state is not enabled by the fail-closed lifecycle'
            USING ERRCODE = '23514';
    END IF;

    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_duno_model_migration_task_lifecycle_event_complete
    AFTER INSERT OR UPDATE ON duno_data_model_migration_task
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION duno_require_model_migration_task_lifecycle_event();

CREATE FUNCTION duno_reject_model_migration_task_delete() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'migration task records are immutable and cannot be deleted'
        USING ERRCODE = '55000';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_model_migration_task_immutable
    BEFORE DELETE ON duno_data_model_migration_task
    FOR EACH ROW EXECUTE FUNCTION duno_reject_model_migration_task_delete();
