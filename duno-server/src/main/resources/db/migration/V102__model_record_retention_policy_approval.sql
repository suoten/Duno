-- Versioned model-record retention policies. Proposals and decisions are separate immutable records.
CREATE TABLE duno_data_model_retention_policy_version (
    id BIGSERIAL PRIMARY KEY,
    model_id BIGINT NOT NULL REFERENCES duno_data_model(id) ON DELETE RESTRICT,
    version BIGINT NOT NULL CHECK (version > 0),
    minimum_age_days INTEGER NOT NULL CHECK (minimum_age_days BETWEEN 30 AND 3650),
    proposed_by BIGINT NOT NULL REFERENCES duno_user(id) ON DELETE RESTRICT,
    proposed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reason VARCHAR(1000) NOT NULL CHECK (length(btrim(reason)) > 0),
    CONSTRAINT uq_duno_model_retention_policy_version UNIQUE (model_id, version),
    CONSTRAINT uq_duno_model_retention_policy_identity UNIQUE (id, model_id)
);

CREATE TABLE duno_data_model_retention_policy_approval (
    id BIGSERIAL PRIMARY KEY,
    policy_version_id BIGINT NOT NULL UNIQUE REFERENCES duno_data_model_retention_policy_version(id) ON DELETE RESTRICT,
    decision VARCHAR(16) NOT NULL CHECK (decision IN ('APPROVED', 'REJECTED')),
    decided_by BIGINT NOT NULL REFERENCES duno_user(id) ON DELETE RESTRICT,
    decided_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    decision_note VARCHAR(1000) NOT NULL DEFAULT ''
);

CREATE INDEX idx_duno_model_retention_policy_latest
    ON duno_data_model_retention_policy_version(model_id, version DESC);

CREATE FUNCTION duno_guard_model_retention_policy_version() RETURNS trigger AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'model retention policy versions are immutable'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.version <> COALESCE((SELECT MAX(version) + 1
                                  FROM duno_data_model_retention_policy_version
                                 WHERE model_id = NEW.model_id), 1) THEN
        RAISE EXCEPTION 'model retention policy version must be sequential'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_guard_model_retention_policy_version
    BEFORE INSERT OR UPDATE OR DELETE ON duno_data_model_retention_policy_version
    FOR EACH ROW EXECUTE FUNCTION duno_guard_model_retention_policy_version();

CREATE FUNCTION duno_guard_model_retention_policy_approval() RETURNS trigger AS $$
DECLARE
    proposer BIGINT;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'model retention policy approvals are immutable'
            USING ERRCODE = '23514';
    END IF;
    SELECT proposed_by INTO proposer
      FROM duno_data_model_retention_policy_version
     WHERE id = NEW.policy_version_id FOR UPDATE;
    IF NOT FOUND OR proposer = NEW.decided_by THEN
        RAISE EXCEPTION 'retention policy approval requires an independent reviewer'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_guard_model_retention_policy_approval
    BEFORE INSERT OR UPDATE OR DELETE ON duno_data_model_retention_policy_approval
    FOR EACH ROW EXECUTE FUNCTION duno_guard_model_retention_policy_approval();

COMMENT ON TABLE duno_data_model_retention_policy_version IS
    'Append-only model-record retention policy proposals. Only independently approved versions are effective.';
COMMENT ON TABLE duno_data_model_retention_policy_approval IS
    'Append-only independent approval or rejection decisions for model-record retention policy versions.';
