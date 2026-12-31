-- Record the one-time immutable install-manifest binding in the append-only task event stream.
CREATE OR REPLACE FUNCTION duno_validate_model_migration_task_event() RETURNS trigger AS $$
DECLARE
    current_status VARCHAR(24);
    task_creator BIGINT;
    manifest_digest CHAR(64);
BEGIN
    SELECT status, created_by, install_manifest_sha256
      INTO current_status, task_creator, manifest_digest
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
    ELSIF NEW.event_type = 'TASK_INSTALL_MANIFEST_BOUND' THEN
        IF NEW.from_status IS DISTINCT FROM 'PREPARED'
           OR NEW.to_status IS DISTINCT FROM 'PREPARED'
           OR current_status IS DISTINCT FROM 'PREPARED'
           OR manifest_digest IS NULL THEN
            RAISE EXCEPTION 'install manifest binding event requires a prepared task with a persisted manifest'
                USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'unsupported migration task event type' USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
