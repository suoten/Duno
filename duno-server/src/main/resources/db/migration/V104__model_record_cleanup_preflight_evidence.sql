-- A second, immutable safety check after approval and immediately before any future executor.
-- This evidence never authorizes or performs physical deletion.
CREATE TABLE duno_data_model_cleanup_preflight (
    id BIGSERIAL PRIMARY KEY,
    cleanup_batch_id BIGINT NOT NULL REFERENCES duno_data_model_cleanup_batch(id) ON DELETE RESTRICT,
    cleanup_batch_decision_id BIGINT REFERENCES duno_data_model_cleanup_batch_decision(id) ON DELETE RESTRICT,
    model_id BIGINT NOT NULL REFERENCES duno_data_model(id) ON DELETE RESTRICT,
    retention_policy_version_id BIGINT NOT NULL
        REFERENCES duno_data_model_retention_policy_version(id) ON DELETE RESTRICT,
    release_number INTEGER NOT NULL CHECK (release_number > 0),
    release_sha256 CHAR(64) NOT NULL CHECK (release_sha256 ~ '^[0-9a-f]{64}$'),
    approved_snapshot_sha256 CHAR(64) NOT NULL CHECK (approved_snapshot_sha256 ~ '^[0-9a-f]{64}$'),
    checked_snapshot_sha256 CHAR(64) NOT NULL CHECK (checked_snapshot_sha256 ~ '^[0-9a-f]{64}$'),
    checked_candidate_count INTEGER NOT NULL CHECK (checked_candidate_count BETWEEN 0 AND 5001),
    preflight_status VARCHAR(24) NOT NULL CHECK (preflight_status IN ('READY_FOR_REVIEW', 'BLOCKED')),
    blockers_json JSONB NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(blockers_json) = 'array'),
    performed_by BIGINT NOT NULL REFERENCES duno_user(id) ON DELETE RESTRICT,
    performed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    physical_deletion_enabled BOOLEAN NOT NULL DEFAULT FALSE CHECK (physical_deletion_enabled = FALSE)
);

CREATE INDEX idx_duno_cleanup_preflight_batch
    ON duno_data_model_cleanup_preflight(cleanup_batch_id, performed_at DESC, id DESC);

CREATE FUNCTION duno_guard_model_cleanup_preflight() RETURNS trigger AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'model cleanup preflight evidence is immutable'
            USING ERRCODE = '23514';
    END IF;
    IF jsonb_array_length(NEW.blockers_json) = 0 AND NEW.preflight_status <> 'READY_FOR_REVIEW' THEN
        RAISE EXCEPTION 'empty blocker list requires READY_FOR_REVIEW'
            USING ERRCODE = '23514';
    END IF;
    IF jsonb_array_length(NEW.blockers_json) > 0 AND NEW.preflight_status <> 'BLOCKED' THEN
        RAISE EXCEPTION 'blockers require BLOCKED preflight status'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.preflight_status = 'READY_FOR_REVIEW' AND (
        NEW.cleanup_batch_decision_id IS NULL
        OR NEW.checked_snapshot_sha256 <> NEW.approved_snapshot_sha256
        OR NEW.checked_candidate_count <> (
            SELECT candidate_count FROM duno_data_model_cleanup_batch WHERE id = NEW.cleanup_batch_id
        )
    ) THEN
        RAISE EXCEPTION 'READY_FOR_REVIEW requires an approved batch and an identical candidate snapshot'
            USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM duno_data_model_cleanup_batch b
        WHERE b.id = NEW.cleanup_batch_id AND b.model_id = NEW.model_id
          AND b.retention_policy_version_id = NEW.retention_policy_version_id
          AND b.release_number = NEW.release_number
          AND b.release_sha256 = NEW.release_sha256
          AND b.snapshot_sha256 = NEW.approved_snapshot_sha256
    ) THEN
        RAISE EXCEPTION 'cleanup preflight evidence does not match its immutable batch'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.cleanup_batch_decision_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM duno_data_model_cleanup_batch_decision d
        WHERE d.id = NEW.cleanup_batch_decision_id
          AND d.cleanup_batch_id = NEW.cleanup_batch_id
          AND d.decision = 'APPROVED'
    ) THEN
        RAISE EXCEPTION 'cleanup preflight decision must be the batch approval'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_guard_model_cleanup_preflight
    BEFORE INSERT OR UPDATE OR DELETE ON duno_data_model_cleanup_preflight
    FOR EACH ROW EXECUTE FUNCTION duno_guard_model_cleanup_preflight();

COMMENT ON TABLE duno_data_model_cleanup_preflight IS
    'Append-only second-stage validation evidence; READY_FOR_REVIEW is not permission to delete and physical deletion remains disabled.';
