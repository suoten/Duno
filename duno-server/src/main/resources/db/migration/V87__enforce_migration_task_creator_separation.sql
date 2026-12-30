-- Require the task creator to be independent from both the plan author and approver.
-- The task can only be prepared against a currently approved, unexpired plan for the current draft.
CREATE FUNCTION duno_validate_model_migration_task_creator() RETURNS trigger AS $$
DECLARE
    plan_author BIGINT;
    approval_actor BIGINT;
    recorded_digest CHAR(64);
    approval_digest CHAR(64);
    approval_decision VARCHAR(16);
    approval_expiry TIMESTAMPTZ;
    model_status VARCHAR(24);
    model_version INTEGER;
    published_version INTEGER;
    target_version INTEGER;
    from_release INTEGER;
    record_model_id BIGINT;
BEGIN
    SELECT r.recorded_by, r.plan_sha256, r.target_draft_version, r.from_release, r.model_id,
           a.decided_by, a.plan_sha256, a.decision, a.expires_at,
           m.status, m.version, m.published_version
      INTO plan_author, recorded_digest, target_version, from_release, record_model_id,
           approval_actor, approval_digest, approval_decision, approval_expiry,
           model_status, model_version, published_version
      FROM duno_data_model_migration_record r
      JOIN duno_data_model_migration_approval a ON a.migration_record_id = r.id
      JOIN duno_data_model m ON m.id = r.model_id
     WHERE r.id = NEW.migration_record_id
     FOR UPDATE OF r, a, m;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'migration task requires an approved plan and model'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.model_id IS DISTINCT FROM record_model_id
       OR NEW.plan_sha256 IS DISTINCT FROM recorded_digest
       OR NEW.plan_sha256 IS DISTINCT FROM approval_digest THEN
        RAISE EXCEPTION 'migration task identity or digest does not match its approved plan'
            USING ERRCODE = '23514';
    END IF;
    IF approval_decision IS DISTINCT FROM 'APPROVED'
       OR approval_expiry IS NULL OR approval_expiry <= CURRENT_TIMESTAMP THEN
        RAISE EXCEPTION 'migration task approval is rejected or expired'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.created_by = plan_author OR NEW.created_by = approval_actor THEN
        RAISE EXCEPTION 'migration task creator must differ from plan author and approver'
            USING ERRCODE = '23514';
    END IF;
    IF model_status IS DISTINCT FROM 'DRAFT'
       OR model_version IS DISTINCT FROM target_version
       OR published_version IS DISTINCT FROM from_release THEN
        RAISE EXCEPTION 'migration task model draft changed after approval'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.status IS DISTINCT FROM 'PREPARED'
       OR NEW.execution_enabled IS DISTINCT FROM FALSE THEN
        RAISE EXCEPTION 'new migration tasks must remain PREPARED with execution disabled'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_model_migration_task_creator
    BEFORE INSERT ON duno_data_model_migration_task
    FOR EACH ROW EXECUTE FUNCTION duno_validate_model_migration_task_creator();
