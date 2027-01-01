-- Cleanup approval requests bind a complete, bounded candidate snapshot to an approved policy and release.
-- No physical deletion is performed by this migration or by the approval workflow.
CREATE TABLE duno_data_model_cleanup_batch (
    id BIGSERIAL PRIMARY KEY,
    model_id BIGINT NOT NULL REFERENCES duno_data_model(id) ON DELETE RESTRICT,
    retention_policy_version_id BIGINT NOT NULL
        REFERENCES duno_data_model_retention_policy_version(id) ON DELETE RESTRICT,
    release_number INTEGER NOT NULL CHECK (release_number > 0),
    release_sha256 CHAR(64) NOT NULL CHECK (release_sha256 ~ '^[0-9a-f]{64}$'),
    minimum_age_days INTEGER NOT NULL CHECK (minimum_age_days BETWEEN 30 AND 3650),
    candidate_snapshot JSONB NOT NULL,
    snapshot_sha256 CHAR(64) NOT NULL CHECK (snapshot_sha256 ~ '^[0-9a-f]{64}$'),
    candidate_count INTEGER NOT NULL CHECK (candidate_count BETWEEN 1 AND 5000),
    requested_by BIGINT NOT NULL REFERENCES duno_user(id) ON DELETE RESTRICT,
    requester_department_id BIGINT REFERENCES duno_department(id) ON DELETE RESTRICT,
    requester_scope_all BOOLEAN NOT NULL,
    requester_scope_department BOOLEAN NOT NULL,
    requester_scope_department_tree BOOLEAN NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_duno_cleanup_batch_identity UNIQUE (id, model_id),
    CONSTRAINT ck_duno_cleanup_batch_scope CHECK (
        requester_scope_all OR ((requester_scope_department OR requester_scope_department_tree)
                                AND requester_department_id IS NOT NULL))
);

CREATE TABLE duno_data_model_cleanup_batch_decision (
    id BIGSERIAL PRIMARY KEY,
    cleanup_batch_id BIGINT NOT NULL UNIQUE
        REFERENCES duno_data_model_cleanup_batch(id) ON DELETE RESTRICT,
    decision VARCHAR(16) NOT NULL CHECK (decision IN ('APPROVED', 'REJECTED')),
    decided_by BIGINT NOT NULL REFERENCES duno_user(id) ON DELETE RESTRICT,
    decided_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    decision_note VARCHAR(1000) NOT NULL DEFAULT ''
);

CREATE INDEX idx_duno_cleanup_batch_model_requested
    ON duno_data_model_cleanup_batch(model_id, requested_at DESC, id DESC);

CREATE FUNCTION duno_guard_model_cleanup_batch() RETURNS trigger AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'model cleanup approval batches are immutable'
            USING ERRCODE = '23514';
    END IF;
    IF jsonb_typeof(NEW.candidate_snapshot) <> 'array'
       OR jsonb_array_length(NEW.candidate_snapshot) <> NEW.candidate_count THEN
        RAISE EXCEPTION 'cleanup candidate snapshot count mismatch'
            USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM duno_data_model_retention_policy_version p
        JOIN duno_data_model_retention_policy_approval a
          ON a.policy_version_id = p.id AND a.decision = 'APPROVED'
        WHERE p.id = NEW.retention_policy_version_id
          AND p.model_id = NEW.model_id
          AND p.minimum_age_days = NEW.minimum_age_days
    ) THEN
        RAISE EXCEPTION 'cleanup batch must bind an approved model retention policy'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_guard_model_cleanup_batch
    BEFORE INSERT OR UPDATE OR DELETE ON duno_data_model_cleanup_batch
    FOR EACH ROW EXECUTE FUNCTION duno_guard_model_cleanup_batch();

CREATE FUNCTION duno_guard_model_cleanup_batch_decision() RETURNS trigger AS $$
DECLARE
    proposer BIGINT;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'model cleanup batch decisions are immutable'
            USING ERRCODE = '23514';
    END IF;
    SELECT requested_by INTO proposer
      FROM duno_data_model_cleanup_batch
     WHERE id = NEW.cleanup_batch_id FOR UPDATE;
    IF NOT FOUND OR proposer = NEW.decided_by THEN
        RAISE EXCEPTION 'cleanup batch decision requires an independent reviewer'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_guard_model_cleanup_batch_decision
    BEFORE INSERT OR UPDATE OR DELETE ON duno_data_model_cleanup_batch_decision
    FOR EACH ROW EXECUTE FUNCTION duno_guard_model_cleanup_batch_decision();

COMMENT ON TABLE duno_data_model_cleanup_batch IS
    'Immutable bounded candidate snapshots for independent cleanup review; approval does not execute deletion.';
COMMENT ON TABLE duno_data_model_cleanup_batch_decision IS
    'Append-only independent approval or rejection; no physical cleanup executor is implied.';
