ALTER TABLE duno_backup_quarantine_deletion_request
    ADD COLUMN evaluation_id BIGINT REFERENCES duno_backup_retention_evaluation(id);
ALTER TABLE duno_backup_quarantine_deletion_execution
    ADD COLUMN evaluation_id BIGINT REFERENCES duno_backup_retention_evaluation(id);

UPDATE duno_backup_quarantine_deletion_request dr
   SET evaluation_id = q.evaluation_id
  FROM duno_backup_quarantine q
 WHERE q.id = dr.quarantine_id AND dr.evaluation_id IS NULL;
UPDATE duno_backup_quarantine_deletion_execution x
   SET evaluation_id = r.evaluation_id
  FROM duno_backup_quarantine_deletion_request r
 WHERE r.id = x.deletion_request_id AND x.evaluation_id IS NULL;

CREATE INDEX idx_duno_quarantine_deletion_request_evaluation
    ON duno_backup_quarantine_deletion_request(evaluation_id, id DESC)
    WHERE evaluation_id IS NOT NULL;
CREATE INDEX idx_duno_quarantine_deletion_execution_evaluation
    ON duno_backup_quarantine_deletion_execution(evaluation_id, id DESC)
    WHERE evaluation_id IS NOT NULL;

CREATE OR REPLACE FUNCTION duno_guard_backup_quarantine_deletion_provenance() RETURNS trigger AS $$
DECLARE
    quarantine_evaluation_id BIGINT;
    reservation_evaluation_id BIGINT;
    evaluation_status VARCHAR(16);
    evaluation_policy_version BIGINT;
    active_policy_version BIGINT;
    evaluation_candidates JSONB;
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF OLD.evaluation_id IS DISTINCT FROM NEW.evaluation_id THEN
            RAISE EXCEPTION 'deletion request evaluation provenance is immutable' USING ERRCODE = '23514';
        END IF;
        IF NEW.status <> 'APPROVED' THEN RETURN NEW; END IF;
    ELSIF NEW.evaluation_id IS NULL THEN
        RAISE EXCEPTION 'new deletion requests must reference a retention evaluation' USING ERRCODE = '23514';
    END IF;
    PERFORM pg_advisory_xact_lock(730202);
    SELECT q.evaluation_id, r.evaluation_id
      INTO quarantine_evaluation_id, reservation_evaluation_id
      FROM duno_backup_quarantine q
      JOIN duno_backup_retention_reservation r ON r.id = q.retention_reservation_id
     WHERE q.id = NEW.quarantine_id AND q.backup_artifact_id = NEW.backup_artifact_id
       AND q.status = 'QUARANTINED' AND r.status = 'RESERVED'
     FOR SHARE OF q, r;
    SELECT status, policy_version, candidate_snapshot
      INTO evaluation_status, evaluation_policy_version, evaluation_candidates
      FROM duno_backup_retention_evaluation WHERE id = NEW.evaluation_id FOR SHARE;
    SELECT MAX(version) INTO active_policy_version FROM duno_backup_retention_policy_version;
    IF quarantine_evaluation_id IS DISTINCT FROM NEW.evaluation_id
       OR reservation_evaluation_id IS DISTINCT FROM NEW.evaluation_id
       OR evaluation_status IS DISTINCT FROM 'SUCCEEDED'
       OR evaluation_policy_version IS DISTINCT FROM active_policy_version
       OR active_policy_version IS NULL
       OR NOT (evaluation_candidates @> to_jsonb(NEW.backup_artifact_id))
       OR (TG_OP = 'INSERT' AND (NEW.status <> 'PENDING' OR NEW.approved_by IS NOT NULL
           OR NEW.approved_at IS NOT NULL OR NEW.cancelled_by IS NOT NULL OR NEW.cancelled_at IS NOT NULL)) THEN
        RAISE EXCEPTION 'deletion request must reference a current successful evaluation and its reserved quarantine candidate'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_quarantine_deletion_provenance
    BEFORE INSERT OR UPDATE ON duno_backup_quarantine_deletion_request
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_quarantine_deletion_provenance();

CREATE OR REPLACE FUNCTION duno_guard_backup_quarantine_deletion_execution_provenance() RETURNS trigger AS $$
DECLARE
    request_evaluation_id BIGINT;
    quarantine_evaluation_id BIGINT;
    reservation_evaluation_id BIGINT;
    evaluation_status VARCHAR(16);
    evaluation_policy_version BIGINT;
    active_policy_version BIGINT;
    evaluation_candidates JSONB;
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF OLD.evaluation_id IS DISTINCT FROM NEW.evaluation_id THEN
            RAISE EXCEPTION 'deletion execution evaluation provenance is immutable' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.evaluation_id IS NULL THEN
        RAISE EXCEPTION 'new deletion executions must reference a retention evaluation' USING ERRCODE = '23514';
    END IF;
    PERFORM pg_advisory_xact_lock(730202);
    SELECT dr.evaluation_id, q.evaluation_id, r.evaluation_id
      INTO request_evaluation_id, quarantine_evaluation_id, reservation_evaluation_id
      FROM duno_backup_quarantine_deletion_request dr
      JOIN duno_backup_quarantine q ON q.id = dr.quarantine_id
      JOIN duno_backup_retention_reservation r ON r.id = q.retention_reservation_id
     WHERE dr.id = NEW.deletion_request_id AND dr.quarantine_id = NEW.quarantine_id
       AND dr.backup_artifact_id = NEW.backup_artifact_id AND dr.status = 'APPROVED'
       AND q.status = 'DELETING' AND r.status = 'RESERVED'
     FOR SHARE OF dr, q, r;
    SELECT status, policy_version, candidate_snapshot
      INTO evaluation_status, evaluation_policy_version, evaluation_candidates
      FROM duno_backup_retention_evaluation WHERE id = NEW.evaluation_id FOR SHARE;
    SELECT MAX(version) INTO active_policy_version FROM duno_backup_retention_policy_version;
    IF request_evaluation_id IS DISTINCT FROM NEW.evaluation_id
       OR quarantine_evaluation_id IS DISTINCT FROM NEW.evaluation_id
       OR reservation_evaluation_id IS DISTINCT FROM NEW.evaluation_id
       OR evaluation_status IS DISTINCT FROM 'SUCCEEDED'
       OR evaluation_policy_version IS DISTINCT FROM active_policy_version
       OR active_policy_version IS NULL
       OR NOT (evaluation_candidates @> to_jsonb(NEW.backup_artifact_id))
       OR NEW.status <> 'PREPARING' OR NEW.completed_at IS NOT NULL OR NEW.error_code IS NOT NULL THEN
        RAISE EXCEPTION 'deletion execution must reference an approved current-policy evaluation candidate'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_quarantine_deletion_execution_provenance
    BEFORE INSERT OR UPDATE ON duno_backup_quarantine_deletion_execution
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_quarantine_deletion_execution_provenance();
