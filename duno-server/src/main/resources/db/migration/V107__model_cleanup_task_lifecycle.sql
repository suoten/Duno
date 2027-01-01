-- Persist a fail-closed preparation lifecycle for independently authorized cleanup batches.
-- This is workflow evidence only: no state in this migration enables physical deletion.
CREATE TABLE duno_data_model_cleanup_task (
    id BIGSERIAL PRIMARY KEY,
    cleanup_batch_id BIGINT NOT NULL UNIQUE
        REFERENCES duno_data_model_cleanup_batch(id) ON DELETE RESTRICT,
    execution_authorization_id BIGINT NOT NULL UNIQUE
        REFERENCES duno_data_model_cleanup_execution_authorization(id) ON DELETE RESTRICT,
    created_by BIGINT NOT NULL REFERENCES duno_user(id) ON DELETE RESTRICT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    task_note VARCHAR(1000) NOT NULL CHECK (length(btrim(task_note)) > 0)
);

CREATE TABLE duno_data_model_cleanup_task_event (
    id BIGSERIAL PRIMARY KEY,
    cleanup_task_id BIGINT NOT NULL
        REFERENCES duno_data_model_cleanup_task(id) ON DELETE RESTRICT,
    from_status VARCHAR(24),
    to_status VARCHAR(24) NOT NULL CHECK (
        to_status IN ('CREATED', 'PREPARING', 'PREPARED', 'BLOCKED', 'CANCELLED')),
    actor_user_id BIGINT NOT NULL REFERENCES duno_user(id) ON DELETE RESTRICT,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    event_note VARCHAR(1000) NOT NULL CHECK (length(btrim(event_note)) > 0),
    CONSTRAINT ck_duno_cleanup_task_event_initial CHECK (
        (from_status IS NULL AND to_status = 'CREATED')
        OR (from_status IS NOT NULL AND from_status IN ('CREATED', 'PREPARING', 'PREPARED'))
    )
);

CREATE INDEX idx_duno_cleanup_task_event_history
    ON duno_data_model_cleanup_task_event(cleanup_task_id, occurred_at DESC, id DESC);

CREATE FUNCTION duno_guard_model_cleanup_task() RETURNS trigger AS $$
DECLARE
    authorization_row duno_data_model_cleanup_execution_authorization%ROWTYPE;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'cleanup tasks are immutable; append a lifecycle event'
            USING ERRCODE = '23514';
    END IF;

    SELECT * INTO authorization_row
      FROM duno_data_model_cleanup_execution_authorization
     WHERE id = NEW.execution_authorization_id
       AND cleanup_batch_id = NEW.cleanup_batch_id
     FOR KEY SHARE;
    IF NOT FOUND OR authorization_row.physical_deletion_enabled <> FALSE THEN
        RAISE EXCEPTION 'cleanup task requires a matching fail-closed execution authorization'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.created_by = authorization_row.authorized_by THEN
        RAISE EXCEPTION 'cleanup task creator must be independent of execution authorizer'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_guard_model_cleanup_task
    BEFORE INSERT OR UPDATE OR DELETE ON duno_data_model_cleanup_task
    FOR EACH ROW EXECUTE FUNCTION duno_guard_model_cleanup_task();

CREATE FUNCTION duno_guard_model_cleanup_task_event() RETURNS trigger AS $$
DECLARE
    task_row duno_data_model_cleanup_task%ROWTYPE;
    authorization_actor BIGINT;
    current_status VARCHAR(24);
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'cleanup task events are immutable'
            USING ERRCODE = '23514';
    END IF;

    SELECT * INTO task_row
      FROM duno_data_model_cleanup_task
     WHERE id = NEW.cleanup_task_id
     FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'cleanup task does not exist'
            USING ERRCODE = '23503';
    END IF;

    SELECT authorized_by INTO authorization_actor
      FROM duno_data_model_cleanup_execution_authorization
     WHERE id = task_row.execution_authorization_id;

    SELECT to_status INTO current_status
      FROM duno_data_model_cleanup_task_event
     WHERE cleanup_task_id = NEW.cleanup_task_id
     ORDER BY occurred_at DESC, id DESC
     LIMIT 1;

    IF current_status IS NULL THEN
        IF NEW.from_status IS NOT NULL OR NEW.to_status <> 'CREATED'
           OR NEW.actor_user_id <> task_row.created_by THEN
            RAISE EXCEPTION 'cleanup task must begin with its creator recorded as CREATED'
                USING ERRCODE = '23514';
        END IF;
    ELSE
        IF NEW.from_status IS DISTINCT FROM current_status THEN
            RAISE EXCEPTION 'cleanup task event does not continue the current state'
                USING ERRCODE = '23514';
        END IF;
        IF NEW.actor_user_id = authorization_actor THEN
            RAISE EXCEPTION 'execution authorizer cannot operate the cleanup task'
                USING ERRCODE = '23514';
        END IF;
        IF NOT (
            (current_status = 'CREATED' AND NEW.to_status IN ('PREPARING', 'BLOCKED', 'CANCELLED'))
            OR (current_status = 'PREPARING' AND NEW.to_status IN ('PREPARED', 'BLOCKED', 'CANCELLED'))
            OR (current_status = 'PREPARED' AND NEW.to_status IN ('BLOCKED', 'CANCELLED'))
        ) THEN
            RAISE EXCEPTION 'invalid cleanup task state transition: % -> %',
                current_status, NEW.to_status USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_guard_model_cleanup_task_event
    BEFORE INSERT OR UPDATE OR DELETE ON duno_data_model_cleanup_task_event
    FOR EACH ROW EXECUTE FUNCTION duno_guard_model_cleanup_task_event();

CREATE FUNCTION duno_create_initial_model_cleanup_task_event() RETURNS trigger AS $$
BEGIN
    INSERT INTO duno_data_model_cleanup_task_event
        (cleanup_task_id, from_status, to_status, actor_user_id, event_note)
    VALUES (NEW.id, NULL, 'CREATED', NEW.created_by, 'Cleanup task created from independent authorization');
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_create_initial_model_cleanup_task_event
    AFTER INSERT ON duno_data_model_cleanup_task
    FOR EACH ROW EXECUTE FUNCTION duno_create_initial_model_cleanup_task_event();

CREATE FUNCTION duno_guard_model_cleanup_task_truncate() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'cleanup task evidence cannot be truncated'
        USING ERRCODE = '23514';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_guard_model_cleanup_task_truncate
    BEFORE TRUNCATE ON duno_data_model_cleanup_task
    FOR EACH STATEMENT EXECUTE FUNCTION duno_guard_model_cleanup_task_truncate();

CREATE TRIGGER trg_duno_guard_model_cleanup_task_event_truncate
    BEFORE TRUNCATE ON duno_data_model_cleanup_task_event
    FOR EACH STATEMENT EXECUTE FUNCTION duno_guard_model_cleanup_task_truncate();

COMMENT ON TABLE duno_data_model_cleanup_task IS
    'Immutable preparation task created only from independent cleanup authorization; no physical deletion is enabled.';
COMMENT ON TABLE duno_data_model_cleanup_task_event IS
    'Append-only cleanup preparation lifecycle; execution, failure recovery and deletion states are intentionally unavailable until a separately reviewed executor exists.';
