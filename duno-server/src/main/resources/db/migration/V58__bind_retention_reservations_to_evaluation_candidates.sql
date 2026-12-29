ALTER TABLE duno_backup_retention_reservation
    ADD COLUMN evaluation_id BIGINT REFERENCES duno_backup_retention_evaluation(id);

CREATE INDEX idx_duno_backup_retention_reservation_evaluation
    ON duno_backup_retention_reservation(evaluation_id, id DESC)
    WHERE evaluation_id IS NOT NULL;

CREATE OR REPLACE FUNCTION duno_guard_backup_retention_reservation() RETURNS trigger AS $$
DECLARE
    artifact_status VARCHAR(16);
    artifact_created_at TIMESTAMPTZ;
    artifact_kind VARCHAR(32);
    newer_count BIGINT;
    active_policy_version BIGINT;
    required_minimum_age_days INTEGER;
    required_retain_latest_per_kind INTEGER;
    evaluation_policy_version BIGINT;
    evaluation_status VARCHAR(16);
    evaluation_candidates JSONB;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'backup retention reservation records cannot be deleted' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'INSERT' THEN
        PERFORM pg_advisory_xact_lock(730202);
        IF NEW.policy_source <> 'VERSIONED' OR NEW.policy_version IS NULL
           OR NEW.minimum_age_days IS NULL OR NEW.retain_latest_per_kind IS NULL
           OR NEW.evaluation_id IS NULL THEN
            RAISE EXCEPTION 'new retention reservations must reference a versioned policy and evaluation'
                USING ERRCODE = '23514';
        END IF;
        SELECT MAX(version) INTO active_policy_version FROM duno_backup_retention_policy_version;
        IF active_policy_version IS NULL OR NEW.policy_version <> active_policy_version THEN
            RAISE EXCEPTION 'retention reservation must use the current policy version'
                USING ERRCODE = '23514';
        END IF;
        SELECT status, policy_version, candidate_snapshot
          INTO evaluation_status, evaluation_policy_version, evaluation_candidates
          FROM duno_backup_retention_evaluation
         WHERE id = NEW.evaluation_id FOR SHARE;
        IF NOT FOUND OR evaluation_status <> 'SUCCEEDED'
           OR evaluation_policy_version <> active_policy_version
           OR NOT (evaluation_candidates @> to_jsonb(NEW.backup_artifact_id)) THEN
            RAISE EXCEPTION 'reservation must reference a successful current-policy evaluation candidate'
                USING ERRCODE = '23514';
        END IF;
        SELECT status, created_at, backup_kind
          INTO artifact_status, artifact_created_at, artifact_kind
          FROM duno_backup_artifact WHERE id = NEW.backup_artifact_id FOR UPDATE;
        IF NOT FOUND OR artifact_status <> 'ATTESTED' THEN
            RAISE EXCEPTION 'only attested backup artifacts can be reserved' USING ERRCODE = '23514';
        END IF;
        SELECT minimum_age_days, retain_latest_per_kind
          INTO required_minimum_age_days, required_retain_latest_per_kind
          FROM duno_backup_retention_policy_rule
         WHERE policy_version = active_policy_version AND backup_kind = artifact_kind;
        IF NOT FOUND OR NEW.minimum_age_days <> required_minimum_age_days
           OR NEW.retain_latest_per_kind <> required_retain_latest_per_kind THEN
            RAISE EXCEPTION 'retention reservation values must exactly match the active policy for its backup kind'
                USING ERRCODE = '23514';
        END IF;
        PERFORM pg_advisory_xact_lock(hashtextextended(artifact_kind, 730201));
        IF artifact_created_at > CURRENT_TIMESTAMP - (NEW.minimum_age_days * INTERVAL '1 day') THEN
            RAISE EXCEPTION 'backup artifact has not reached the minimum retention age' USING ERRCODE = '23514';
        END IF;
        SELECT COUNT(*) INTO newer_count FROM duno_backup_artifact newer
         WHERE newer.backup_kind = artifact_kind
           AND (newer.created_at, newer.id) > (artifact_created_at, NEW.backup_artifact_id);
        IF newer_count < NEW.retain_latest_per_kind THEN
            RAISE EXCEPTION 'backup artifact is within the per-kind keep window' USING ERRCODE = '23514';
        END IF;
        IF EXISTS (SELECT 1 FROM duno_backup_restore_execution
                    WHERE backup_artifact_id = NEW.backup_artifact_id) THEN
            RAISE EXCEPTION 'backup artifacts with restore history cannot be reserved' USING ERRCODE = '23514';
        END IF;
        IF COALESCE((SELECT status FROM duno_backup_verification
                      WHERE backup_artifact_id = NEW.backup_artifact_id ORDER BY id DESC LIMIT 1), '') <> 'MATCH' THEN
            RAISE EXCEPTION 'latest platform file verification must be MATCH' USING ERRCODE = '23514';
        END IF;
        IF COALESCE((SELECT status FROM duno_backup_archive_inspection
                      WHERE backup_artifact_id = NEW.backup_artifact_id ORDER BY id DESC LIMIT 1), '') <> 'ARCHIVE_VALID' THEN
            RAISE EXCEPTION 'latest archive inspection must be ARCHIVE_VALID' USING ERRCODE = '23514';
        END IF;
        IF NEW.status <> 'RESERVED' OR NEW.released_by IS NOT NULL OR NEW.released_at IS NOT NULL THEN
            RAISE EXCEPTION 'new retention reservations must start RESERVED' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF OLD.status <> 'RESERVED' OR NEW.status <> 'RELEASED'
       OR NEW.id <> OLD.id OR NEW.backup_artifact_id <> OLD.backup_artifact_id
       OR NEW.reserved_by <> OLD.reserved_by OR NEW.reserved_at <> OLD.reserved_at
       OR NEW.minimum_age_days IS DISTINCT FROM OLD.minimum_age_days
       OR NEW.retain_latest_per_kind IS DISTINCT FROM OLD.retain_latest_per_kind
       OR NEW.policy_source IS DISTINCT FROM OLD.policy_source
       OR NEW.policy_version IS DISTINCT FROM OLD.policy_version
       OR NEW.evaluation_id IS DISTINCT FROM OLD.evaluation_id
       OR NEW.released_by IS NULL OR NEW.released_at IS NULL THEN
        RAISE EXCEPTION 'retention reservation identity and policy are immutable; only RESERVED may be released'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
