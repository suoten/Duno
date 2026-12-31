-- Every new migration task must be backed by the latest valid persisted preflight.
-- The model row lock serializes task creation with preflight recording.
CREATE FUNCTION duno_require_model_migration_task_preflight() RETURNS trigger AS $$
DECLARE
    preflight_digest CHAR(64);
    preflight_plan_digest CHAR(64);
    preflight_snapshot JSONB;
    preflight_ready BOOLEAN;
    preflight_recorded_at TIMESTAMPTZ;
    preflight_expires_at TIMESTAMPTZ;
BEGIN
    PERFORM 1
      FROM duno_data_model
     WHERE id = NEW.model_id
     FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'migration task preflight requires an existing model'
            USING ERRCODE = '23514';
    END IF;

    SELECT p.preflight_sha256, p.plan_sha256, p.preflight_snapshot,
           p.review_ready, p.recorded_at, p.expires_at
      INTO preflight_digest, preflight_plan_digest, preflight_snapshot,
           preflight_ready, preflight_recorded_at, preflight_expires_at
      FROM duno_data_model_migration_preflight p
     WHERE p.migration_record_id = NEW.migration_record_id
       AND p.model_id = NEW.model_id
     ORDER BY p.recorded_at DESC, p.id DESC
     LIMIT 1;

    IF NOT FOUND
       OR preflight_plan_digest IS DISTINCT FROM NEW.plan_sha256
       OR preflight_ready IS DISTINCT FROM TRUE
       OR preflight_recorded_at IS NULL
       OR preflight_recorded_at > CURRENT_TIMESTAMP
       OR preflight_expires_at IS NULL
       OR preflight_expires_at <= CURRENT_TIMESTAMP
       OR preflight_digest IS DISTINCT FROM encode(
            digest(convert_to(preflight_snapshot::text, 'UTF8'), 'sha256'), 'hex')::CHAR(64)
       OR preflight_snapshot->>'planSha256' IS DISTINCT FROM NEW.plan_sha256::TEXT
       OR preflight_snapshot->>'integrityVerified' IS DISTINCT FROM 'true'
       OR preflight_snapshot->>'approvalValid' IS DISTINCT FROM 'true'
       OR preflight_snapshot->>'draftCurrent' IS DISTINCT FROM 'true'
       OR preflight_snapshot->>'reviewReady' IS DISTINCT FROM 'true'
       OR preflight_snapshot->>'executionEnabled' IS DISTINCT FROM 'false' THEN
        RAISE EXCEPTION 'migration task requires current, verified persisted preflight evidence'
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_model_migration_task_preflight
    BEFORE INSERT ON duno_data_model_migration_task
    FOR EACH ROW EXECUTE FUNCTION duno_require_model_migration_task_preflight();
