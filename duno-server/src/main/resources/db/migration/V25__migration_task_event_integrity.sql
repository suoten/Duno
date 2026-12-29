-- Bind each prepared task to the exact immutable record, model and plan digest.
ALTER TABLE duno_data_model_migration_record
    ADD CONSTRAINT uq_duno_model_migration_record_identity
    UNIQUE (id, model_id, plan_sha256);

ALTER TABLE duno_data_model_migration_task
    ADD CONSTRAINT fk_duno_model_migration_task_record_identity
    FOREIGN KEY (migration_record_id, model_id, plan_sha256)
    REFERENCES duno_data_model_migration_record (id, model_id, plan_sha256)
    ON DELETE RESTRICT;

-- A task can have only one event of each currently supported lifecycle type.
ALTER TABLE duno_data_model_migration_task_event
    ADD CONSTRAINT uq_duno_model_migration_task_event_type
    UNIQUE (task_id, event_type);

CREATE FUNCTION duno_validate_model_migration_task_event() RETURNS trigger AS $$
DECLARE
    current_status VARCHAR(24);
    task_creator BIGINT;
BEGIN
    SELECT status, created_by
      INTO current_status, task_creator
      FROM duno_data_model_migration_task
     WHERE id = NEW.task_id
     FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'migration task does not exist' USING ERRCODE = '23503';
    END IF;

    IF NEW.event_type = 'TASK_PREPARED' THEN
        IF NEW.from_status IS NOT NULL
           OR NEW.to_status IS DISTINCT FROM 'PREPARED'
           OR current_status IS DISTINCT FROM 'PREPARED'
           OR NEW.actor_user_id <> task_creator THEN
            RAISE EXCEPTION 'invalid TASK_PREPARED event' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.event_type = 'TASK_CANCELLED' THEN
        IF NEW.from_status IS DISTINCT FROM 'PREPARED'
           OR NEW.to_status IS DISTINCT FROM 'CANCELLED'
           OR current_status IS DISTINCT FROM 'CANCELLED' THEN
            RAISE EXCEPTION 'invalid TASK_CANCELLED event' USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'unsupported migration task event type' USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_model_migration_task_event_validate
    BEFORE INSERT ON duno_data_model_migration_task_event
    FOR EACH ROW EXECUTE FUNCTION duno_validate_model_migration_task_event();
