-- Serialize preflight creation and execution authorization on the cleanup batch row.
-- A later BLOCKED preflight must invalidate an earlier READY_FOR_REVIEW preflight.
-- Once authorization is recorded, no newer preflight may be appended for that batch.
CREATE FUNCTION duno_lock_model_cleanup_preflight_batch() RETURNS trigger AS $$
BEGIN
    PERFORM 1
      FROM duno_data_model_cleanup_batch
     WHERE id = NEW.cleanup_batch_id
     FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'cleanup preflight batch does not exist'
            USING ERRCODE = '23503';
    END IF;

    IF EXISTS (
        SELECT 1
          FROM duno_data_model_cleanup_execution_authorization
         WHERE cleanup_batch_id = NEW.cleanup_batch_id
    ) THEN
        RAISE EXCEPTION 'cleanup preflight cannot change after execution authorization'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_cleanup_preflight_lock_batch
    BEFORE INSERT ON duno_data_model_cleanup_preflight
    FOR EACH ROW EXECUTE FUNCTION duno_lock_model_cleanup_preflight_batch();

CREATE FUNCTION duno_require_latest_cleanup_preflight_for_authorization() RETURNS trigger AS $$
DECLARE
    latest_preflight_id BIGINT;
BEGIN
    PERFORM 1
      FROM duno_data_model_cleanup_batch
     WHERE id = NEW.cleanup_batch_id
     FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'cleanup authorization batch does not exist'
            USING ERRCODE = '23503';
    END IF;

    SELECT id INTO latest_preflight_id
      FROM duno_data_model_cleanup_preflight
     WHERE cleanup_batch_id = NEW.cleanup_batch_id
     ORDER BY performed_at DESC, id DESC
     LIMIT 1;

    IF latest_preflight_id IS NULL OR latest_preflight_id <> NEW.cleanup_preflight_id THEN
        RAISE EXCEPTION 'execution authorization must bind the latest cleanup preflight'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_cleanup_authorization_latest_preflight
    BEFORE INSERT ON duno_data_model_cleanup_execution_authorization
    FOR EACH ROW EXECUTE FUNCTION duno_require_latest_cleanup_preflight_for_authorization();

COMMENT ON FUNCTION duno_lock_model_cleanup_preflight_batch() IS
    'Serializes cleanup preflight creation against authorization and prevents post-authorization preflight changes.';
COMMENT ON FUNCTION duno_require_latest_cleanup_preflight_for_authorization() IS
    'Requires execution authorization to bind the latest immutable preflight evidence for its cleanup batch.';
