-- Allow heartbeat-only updates while a deletion is PREPARING, and preserve
-- immediate file evidence for synchronous failures as well as stale-process recovery.
CREATE OR REPLACE FUNCTION duno_guard_backup_quarantine_deletion_execution() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'physical deletion execution history cannot be deleted' USING ERRCODE = '23514';
    END IF;

    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PREPARING' OR NEW.completed_at IS NOT NULL OR NEW.error_code IS NOT NULL
           OR NEW.recovery_assessment IS NOT NULL OR NEW.recovery_checked_at IS NOT NULL
           OR NEW.recovery_observed_sha256 IS NOT NULL OR NEW.recovery_observed_size_bytes IS NOT NULL
           OR NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_request r
                           WHERE r.id = NEW.deletion_request_id AND r.quarantine_id = NEW.quarantine_id
                             AND r.backup_artifact_id = NEW.backup_artifact_id AND r.status = 'APPROVED')
           OR NOT EXISTS (SELECT 1 FROM duno_backup_quarantine q
                           WHERE q.id = NEW.quarantine_id AND q.backup_artifact_id = NEW.backup_artifact_id
                             AND q.status = 'DELETING') THEN
            RAISE EXCEPTION 'deletion execution requires an approved request and DELETING quarantine'
                USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF OLD.id <> NEW.id OR OLD.deletion_request_id <> NEW.deletion_request_id
       OR OLD.quarantine_id <> NEW.quarantine_id OR OLD.backup_artifact_id <> NEW.backup_artifact_id
       OR OLD.evaluation_id IS DISTINCT FROM NEW.evaluation_id
       OR OLD.verified_sha256 <> NEW.verified_sha256
       OR OLD.verified_size_bytes <> NEW.verified_size_bytes
       OR OLD.started_at <> NEW.started_at OR OLD.executed_by <> NEW.executed_by
       OR OLD.status <> 'PREPARING' THEN
        RAISE EXCEPTION 'deletion execution identity and manifest are immutable' USING ERRCODE = '23514';
    END IF;

    IF NEW.status = 'PREPARING' THEN
        IF NEW.completed_at IS DISTINCT FROM OLD.completed_at
           OR NEW.error_code IS DISTINCT FROM OLD.error_code
           OR NEW.recovery_assessment IS DISTINCT FROM OLD.recovery_assessment
           OR NEW.recovery_checked_at IS DISTINCT FROM OLD.recovery_checked_at
           OR NEW.recovery_observed_sha256 IS DISTINCT FROM OLD.recovery_observed_sha256
           OR NEW.recovery_observed_size_bytes IS DISTINCT FROM OLD.recovery_observed_size_bytes
           OR NEW.last_heartbeat_at <= OLD.last_heartbeat_at THEN
            RAISE EXCEPTION 'only a monotonic heartbeat update is allowed while deletion is PREPARING'
                USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF NEW.status NOT IN ('SUCCEEDED', 'FAILED') OR NEW.completed_at IS NULL
       OR NEW.last_heartbeat_at < OLD.last_heartbeat_at
       OR (NEW.status = 'SUCCEEDED' AND (NEW.error_code IS NOT NULL
           OR NEW.recovery_assessment IS DISTINCT FROM OLD.recovery_assessment
           OR NEW.recovery_checked_at IS DISTINCT FROM OLD.recovery_checked_at
           OR NEW.recovery_observed_sha256 IS DISTINCT FROM OLD.recovery_observed_sha256
           OR NEW.recovery_observed_size_bytes IS DISTINCT FROM OLD.recovery_observed_size_bytes))
       OR (NEW.status = 'FAILED' AND NEW.error_code IS NULL)
       OR (NEW.recovery_assessment IS NOT NULL AND NEW.recovery_checked_at IS NULL) THEN
        RAISE EXCEPTION 'deletion execution only permits a valid terminal transition with immutable evidence'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION duno_guard_backup_quarantine_deletion_review() RETURNS trigger AS $$
DECLARE
    execution_status VARCHAR(16);
    execution_error VARCHAR(64);
    recovery_assessment VARCHAR(24);
    execution_quarantine_id BIGINT;
    execution_actor BIGINT;
    request_actor BIGINT;
    approval_actor BIGINT;
    reviewer_is_active BOOLEAN;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'manual deletion review records are append-only' USING ERRCODE = '23514';
    END IF;

    SELECT e.status, e.error_code, e.recovery_assessment, e.quarantine_id, e.executed_by,
           r.requested_by, r.approved_by
      INTO execution_status, execution_error, recovery_assessment, execution_quarantine_id,
           execution_actor, request_actor, approval_actor
      FROM duno_backup_quarantine_deletion_execution e
      JOIN duno_backup_quarantine_deletion_request r ON r.id = e.deletion_request_id
     WHERE e.id = NEW.deletion_execution_id;

    IF NOT FOUND OR execution_status IS DISTINCT FROM 'FAILED'
       OR execution_error NOT IN ('EXECUTION_INTERRUPTED', 'FILESYSTEM_DELETE_FAILED',
           'DELETE_VALIDATION_FAILED', 'DIGEST_MISMATCH', 'SIZE_MISMATCH',
           'FILE_MISSING_OR_UNSAFE', 'SHA256_UNAVAILABLE')
       OR recovery_assessment IS NULL OR execution_quarantine_id IS DISTINCT FROM NEW.quarantine_id THEN
        RAISE EXCEPTION 'manual review requires a failed deletion execution with captured file evidence'
            USING ERRCODE = '23514';
    END IF;

    IF NEW.reviewed_by IN (execution_actor, request_actor, approval_actor) THEN
        RAISE EXCEPTION 'manual reviewer must be independent of executor, requester and approver'
            USING ERRCODE = '23514';
    END IF;

    SELECT EXISTS (
        SELECT 1 FROM duno_user WHERE id = NEW.reviewed_by AND status = 'ACTIVE'
    ) INTO reviewer_is_active;
    IF NOT reviewer_is_active THEN
        RAISE EXCEPTION 'manual reviewer must be an active user' USING ERRCODE = '23514';
    END IF;

    IF NEW.disposition = 'RETRY_APPROVED'
       AND (recovery_assessment IS DISTINCT FROM 'PRESENT_MATCH'
            OR execution_error NOT IN ('EXECUTION_INTERRUPTED', 'FILESYSTEM_DELETE_FAILED')) THEN
        RAISE EXCEPTION 'retry requires a matching file and an interruption or filesystem-delete failure'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP INDEX IF EXISTS idx_duno_quarantine_delete_pending_review;
CREATE INDEX idx_duno_quarantine_delete_pending_review
    ON duno_backup_quarantine_deletion_execution(recovery_checked_at, id)
    WHERE status = 'FAILED' AND recovery_assessment IS NOT NULL;
