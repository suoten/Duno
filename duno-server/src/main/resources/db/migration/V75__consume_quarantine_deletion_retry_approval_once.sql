-- A RETRY_APPROVED review is a one-time authorization, consumed atomically
-- with creation of the next PREPARING execution and linked to both attempts.
CREATE TABLE duno_backup_quarantine_deletion_retry_consumption (
    id BIGSERIAL PRIMARY KEY,
    review_id BIGINT NOT NULL UNIQUE
        REFERENCES duno_backup_quarantine_deletion_review(id),
    prior_execution_id BIGINT NOT NULL UNIQUE
        REFERENCES duno_backup_quarantine_deletion_execution(id),
    retry_execution_id BIGINT NOT NULL UNIQUE
        REFERENCES duno_backup_quarantine_deletion_execution(id),
    consumed_by BIGINT NOT NULL REFERENCES duno_user(id),
    consumed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_duno_quarantine_retry_distinct_executions
        CHECK (prior_execution_id <> retry_execution_id)
);

CREATE INDEX idx_duno_quarantine_retry_consumption_history
    ON duno_backup_quarantine_deletion_retry_consumption(id DESC);

CREATE FUNCTION duno_guard_backup_quarantine_deletion_retry_consumption() RETURNS trigger AS $$
DECLARE
    review_row RECORD;
    retry_row RECORD;
    request_row RECORD;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'retry approval consumption is append-only' USING ERRCODE = '23514';
    END IF;

    SELECT r.id, r.deletion_execution_id, r.quarantine_id, r.disposition, r.reviewed_by,
           e.status AS prior_status, e.error_code AS prior_error, e.recovery_assessment,
           e.quarantine_id AS prior_quarantine, e.deletion_request_id AS prior_request,
           e.backup_artifact_id AS prior_artifact, e.evaluation_id AS prior_evaluation,
           e.verified_sha256 AS prior_sha256, e.verified_size_bytes AS prior_size,
           e.executed_by AS prior_executor
      INTO review_row
      FROM duno_backup_quarantine_deletion_review r
      JOIN duno_backup_quarantine_deletion_execution e ON e.id = r.deletion_execution_id
     WHERE r.id = NEW.review_id
     FOR UPDATE OF r, e;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'retry approval review or prior execution does not exist' USING ERRCODE = '23514';
    END IF;

    SELECT id, deletion_request_id, quarantine_id, backup_artifact_id, evaluation_id,
           status, verified_sha256, verified_size_bytes, executed_by
      INTO retry_row
      FROM duno_backup_quarantine_deletion_execution
     WHERE id = NEW.retry_execution_id
     FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'retry execution does not exist' USING ERRCODE = '23514';
    END IF;

    SELECT id, quarantine_id, backup_artifact_id, evaluation_id, requested_by, approved_by, status
      INTO request_row
      FROM duno_backup_quarantine_deletion_request
     WHERE id = review_row.prior_request;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'original deletion request does not exist' USING ERRCODE = '23514';
    END IF;

    IF review_row.disposition IS DISTINCT FROM 'RETRY_APPROVED'
       OR review_row.deletion_execution_id IS DISTINCT FROM NEW.prior_execution_id
       OR review_row.quarantine_id IS DISTINCT FROM review_row.prior_quarantine
       OR review_row.prior_status IS DISTINCT FROM 'FAILED'
       OR review_row.recovery_assessment IS DISTINCT FROM 'PRESENT_MATCH'
       OR review_row.prior_error NOT IN ('EXECUTION_INTERRUPTED', 'FILESYSTEM_DELETE_FAILED')
       OR retry_row.status IS DISTINCT FROM 'PREPARING'
       OR retry_row.deletion_request_id IS DISTINCT FROM review_row.prior_request
       OR retry_row.quarantine_id IS DISTINCT FROM review_row.prior_quarantine
       OR retry_row.backup_artifact_id IS DISTINCT FROM review_row.prior_artifact
       OR retry_row.evaluation_id IS DISTINCT FROM review_row.prior_evaluation
       OR retry_row.verified_sha256 IS DISTINCT FROM review_row.prior_sha256
       OR retry_row.verified_size_bytes IS DISTINCT FROM review_row.prior_size
       OR retry_row.executed_by IS DISTINCT FROM NEW.consumed_by
       OR request_row.id IS DISTINCT FROM review_row.prior_request
       OR request_row.quarantine_id IS DISTINCT FROM review_row.prior_quarantine
       OR request_row.backup_artifact_id IS DISTINCT FROM review_row.prior_artifact
       OR request_row.evaluation_id IS DISTINCT FROM review_row.prior_evaluation
       OR request_row.status IS DISTINCT FROM 'APPROVED'
       OR NEW.consumed_by IN (review_row.reviewed_by, review_row.prior_executor,
                              request_row.requested_by, request_row.approved_by)
       OR NEW.consumed_at IS DISTINCT FROM CURRENT_TIMESTAMP
       OR EXISTS (
           SELECT 1 FROM duno_backup_quarantine_deletion_execution later
            WHERE later.quarantine_id = review_row.prior_quarantine
              AND later.id > NEW.prior_execution_id AND later.id < NEW.retry_execution_id
       ) THEN
        RAISE EXCEPTION 'retry approval does not authorize this execution or actor'
            USING ERRCODE = '23514';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM duno_user WHERE id = NEW.consumed_by AND status = 'ACTIVE') THEN
        RAISE EXCEPTION 'retry executor must be an active user' USING ERRCODE = '23514';
    END IF;

    -- Keep the audit inseparable from consumption, including direct SQL attempts.
    INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
    VALUES ('BACKUP_QUARANTINE_DELETION_RETRY_APPROVAL_CONSUMED',
            NEW.consumed_by, NEW.consumed_by, jsonb_build_object(
                'deletionRequestId', review_row.prior_request,
                'quarantineId', review_row.prior_quarantine,
                'priorExecutionId', NEW.prior_execution_id,
                'retryExecutionId', NEW.retry_execution_id,
                'reviewId', NEW.review_id,
                'evaluationId', review_row.prior_evaluation,
                'sha256', retry_row.verified_sha256,
                'sizeBytes', retry_row.verified_size_bytes));
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_quarantine_retry_consumption_guard
    BEFORE INSERT OR UPDATE OR DELETE ON duno_backup_quarantine_deletion_retry_consumption
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_quarantine_deletion_retry_consumption();
