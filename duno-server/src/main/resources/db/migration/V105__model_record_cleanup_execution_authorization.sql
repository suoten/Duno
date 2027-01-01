-- A separate, immutable authorization is required after the second-stage preflight.
-- This records permission to proceed to a future executor; it never performs deletion.
CREATE TABLE duno_data_model_cleanup_execution_authorization (
    id BIGSERIAL PRIMARY KEY,
    cleanup_batch_id BIGINT NOT NULL UNIQUE
        REFERENCES duno_data_model_cleanup_batch(id) ON DELETE RESTRICT,
    cleanup_preflight_id BIGINT NOT NULL UNIQUE
        REFERENCES duno_data_model_cleanup_preflight(id) ON DELETE RESTRICT,
    cleanup_batch_decision_id BIGINT NOT NULL
        REFERENCES duno_data_model_cleanup_batch_decision(id) ON DELETE RESTRICT,
    model_id BIGINT NOT NULL REFERENCES duno_data_model(id) ON DELETE RESTRICT,
    retention_policy_version_id BIGINT NOT NULL
        REFERENCES duno_data_model_retention_policy_version(id) ON DELETE RESTRICT,
    release_number INTEGER NOT NULL CHECK (release_number > 0),
    release_sha256 CHAR(64) NOT NULL CHECK (release_sha256 ~ '^[0-9a-f]{64}$'),
    snapshot_sha256 CHAR(64) NOT NULL CHECK (snapshot_sha256 ~ '^[0-9a-f]{64}$'),
    candidate_count INTEGER NOT NULL CHECK (candidate_count BETWEEN 1 AND 5000),
    authorized_by BIGINT NOT NULL REFERENCES duno_user(id) ON DELETE RESTRICT,
    authorized_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    authorization_note VARCHAR(1000) NOT NULL CHECK (length(btrim(authorization_note)) > 0),
    physical_deletion_enabled BOOLEAN NOT NULL DEFAULT FALSE CHECK (physical_deletion_enabled = FALSE)
);

CREATE INDEX idx_duno_cleanup_execution_authorization_model
    ON duno_data_model_cleanup_execution_authorization(model_id, authorized_at DESC, id DESC);

CREATE FUNCTION duno_guard_model_cleanup_execution_authorization() RETURNS trigger AS $$
DECLARE
    batch_row duno_data_model_cleanup_batch%ROWTYPE;
    decision_row duno_data_model_cleanup_batch_decision%ROWTYPE;
    preflight_row duno_data_model_cleanup_preflight%ROWTYPE;
    latest_approved_policy_id BIGINT;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'cleanup execution authorizations are immutable'
            USING ERRCODE = '23514';
    END IF;

    SELECT * INTO batch_row
      FROM duno_data_model_cleanup_batch
     WHERE id = NEW.cleanup_batch_id
     FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'cleanup batch does not exist'
            USING ERRCODE = '23503';
    END IF;

    SELECT * INTO decision_row
      FROM duno_data_model_cleanup_batch_decision
     WHERE id = NEW.cleanup_batch_decision_id
       AND cleanup_batch_id = NEW.cleanup_batch_id
       AND decision = 'APPROVED'
     FOR KEY SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'execution authorization requires the batch approval'
            USING ERRCODE = '23514';
    END IF;

    SELECT * INTO preflight_row
      FROM duno_data_model_cleanup_preflight
     WHERE id = NEW.cleanup_preflight_id
       AND cleanup_batch_id = NEW.cleanup_batch_id
       AND preflight_status = 'READY_FOR_REVIEW'
       AND cleanup_batch_decision_id = NEW.cleanup_batch_decision_id
       AND physical_deletion_enabled = FALSE
     FOR KEY SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'execution authorization requires a ready preflight for the approved batch'
            USING ERRCODE = '23514';
    END IF;

    SELECT p.id INTO latest_approved_policy_id
      FROM duno_data_model_retention_policy_version p
      JOIN duno_data_model_retention_policy_approval a
        ON a.policy_version_id = p.id AND a.decision = 'APPROVED'
     WHERE p.model_id = batch_row.model_id
     ORDER BY p.version DESC
     LIMIT 1;

    IF latest_approved_policy_id IS NULL
       OR latest_approved_policy_id <> batch_row.retention_policy_version_id THEN
        RAISE EXCEPTION 'cleanup batch retention policy is no longer the latest approved policy'
            USING ERRCODE = '23514';
    END IF;

    IF NEW.model_id <> batch_row.model_id
       OR NEW.retention_policy_version_id <> batch_row.retention_policy_version_id
       OR NEW.release_number <> batch_row.release_number
       OR NEW.release_sha256 <> batch_row.release_sha256
       OR NEW.snapshot_sha256 <> batch_row.snapshot_sha256
       OR NEW.candidate_count <> batch_row.candidate_count
       OR preflight_row.approved_snapshot_sha256 <> batch_row.snapshot_sha256
       OR preflight_row.checked_snapshot_sha256 <> batch_row.snapshot_sha256
       OR preflight_row.checked_candidate_count <> batch_row.candidate_count THEN
        RAISE EXCEPTION 'execution authorization does not match the approved cleanup snapshot'
            USING ERRCODE = '23514';
    END IF;

    IF NEW.authorized_by IN (batch_row.requested_by, decision_row.decided_by, preflight_row.performed_by) THEN
        RAISE EXCEPTION 'execution authorization requires an independent administrator'
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_guard_model_cleanup_execution_authorization
    BEFORE INSERT OR UPDATE OR DELETE ON duno_data_model_cleanup_execution_authorization
    FOR EACH ROW EXECUTE FUNCTION duno_guard_model_cleanup_execution_authorization();

CREATE FUNCTION duno_guard_model_cleanup_execution_authorization_truncate() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'cleanup execution authorizations cannot be truncated'
        USING ERRCODE = '23514';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_guard_model_cleanup_execution_authorization_truncate
    BEFORE TRUNCATE ON duno_data_model_cleanup_execution_authorization
    FOR EACH STATEMENT EXECUTE FUNCTION duno_guard_model_cleanup_execution_authorization_truncate();

COMMENT ON TABLE duno_data_model_cleanup_execution_authorization IS
    'Append-only independent authorization bound to an approved cleanup batch and READY preflight; physical deletion remains disabled.';
