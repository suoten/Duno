ALTER TABLE duno_backup_quarantine
    ADD COLUMN evaluation_id BIGINT REFERENCES duno_backup_retention_evaluation(id);

CREATE INDEX idx_duno_backup_quarantine_evaluation
    ON duno_backup_quarantine(evaluation_id, id DESC)
    WHERE evaluation_id IS NOT NULL;

CREATE OR REPLACE FUNCTION duno_guard_backup_quarantine_evaluation() RETURNS trigger AS $$
DECLARE
    reservation_evaluation_id BIGINT;
    evaluation_status VARCHAR(16);
    evaluation_policy_version BIGINT;
    active_policy_version BIGINT;
    evaluation_candidates JSONB;
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF OLD.evaluation_id IS DISTINCT FROM NEW.evaluation_id THEN
            RAISE EXCEPTION 'quarantine evaluation provenance is immutable' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.evaluation_id IS NULL THEN
        RAISE EXCEPTION 'new quarantine records must reference a retention evaluation'
            USING ERRCODE = '23514';
    END IF;
    PERFORM pg_advisory_xact_lock(730202);
    SELECT r.evaluation_id INTO reservation_evaluation_id
      FROM duno_backup_retention_reservation r
     WHERE r.id = NEW.retention_reservation_id
       AND r.backup_artifact_id = NEW.backup_artifact_id
       AND r.status = 'RESERVED'
     FOR SHARE;
    SELECT status, policy_version, candidate_snapshot
      INTO evaluation_status, evaluation_policy_version, evaluation_candidates
      FROM duno_backup_retention_evaluation
     WHERE id = NEW.evaluation_id FOR SHARE;
    SELECT MAX(version) INTO active_policy_version
      FROM duno_backup_retention_policy_version;
    IF reservation_evaluation_id IS DISTINCT FROM NEW.evaluation_id
       OR evaluation_status IS DISTINCT FROM 'SUCCEEDED'
       OR evaluation_policy_version IS DISTINCT FROM active_policy_version
       OR active_policy_version IS NULL
       OR NOT (evaluation_candidates @> to_jsonb(NEW.backup_artifact_id)) THEN
        RAISE EXCEPTION 'quarantine must reference the current successful evaluation and its reserved candidate'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_quarantine_evaluation
    BEFORE INSERT OR UPDATE ON duno_backup_quarantine
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_quarantine_evaluation();
