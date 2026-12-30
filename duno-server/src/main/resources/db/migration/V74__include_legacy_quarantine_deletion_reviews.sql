-- Legacy failed deletions without structured evidence may only be escalated.
-- Missing evidence must never authorize a retry or filesystem restoration.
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
    expected_sha256 VARCHAR(64);
    expected_size BIGINT;
    observed_sha256 VARCHAR(64);
    observed_size BIGINT;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'manual deletion review records are append-only' USING ERRCODE = '23514';
    END IF;

    SELECT e.status, e.error_code, e.recovery_assessment, e.quarantine_id, e.executed_by,
           r.requested_by, r.approved_by, e.verified_sha256, e.verified_size_bytes,
           e.recovery_observed_sha256, e.recovery_observed_size_bytes
      INTO execution_status, execution_error, recovery_assessment, execution_quarantine_id,
           execution_actor, request_actor, approval_actor, expected_sha256, expected_size,
           observed_sha256, observed_size
      FROM duno_backup_quarantine_deletion_execution e
      JOIN duno_backup_quarantine_deletion_request r ON r.id = e.deletion_request_id
     WHERE e.id = NEW.deletion_execution_id;

    IF NOT FOUND OR execution_status IS DISTINCT FROM 'FAILED'
       OR execution_error NOT IN ('EXECUTION_INTERRUPTED', 'FILESYSTEM_DELETE_FAILED',
           'DELETE_VALIDATION_FAILED', 'DIGEST_MISMATCH', 'SIZE_MISMATCH',
           'FILE_MISSING_OR_UNSAFE', 'SHA256_UNAVAILABLE')
       OR (recovery_assessment IS NULL AND NEW.disposition <> 'ESCALATED')
       OR execution_quarantine_id IS DISTINCT FROM NEW.quarantine_id THEN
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

    IF NEW.disposition = 'RESTORE_STAGED'
       AND (recovery_assessment IS DISTINCT FROM 'STAGED_MATCH'
            OR execution_error IS DISTINCT FROM 'EXECUTION_INTERRUPTED'
            OR observed_sha256 IS DISTINCT FROM expected_sha256
            OR observed_size IS DISTINCT FROM expected_size) THEN
        RAISE EXCEPTION 'staged restore requires an interrupted execution and matching immutable digest and size'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE INDEX idx_duno_quarantine_delete_pending_review_all_evidence
    ON duno_backup_quarantine_deletion_execution (recovery_checked_at ASC NULLS FIRST, id)
    WHERE status = 'FAILED'
      AND error_code IN ('EXECUTION_INTERRUPTED', 'FILESYSTEM_DELETE_FAILED',
          'DELETE_VALIDATION_FAILED', 'DIGEST_MISMATCH', 'SIZE_MISMATCH',
          'FILE_MISSING_OR_UNSAFE', 'SHA256_UNAVAILABLE');
