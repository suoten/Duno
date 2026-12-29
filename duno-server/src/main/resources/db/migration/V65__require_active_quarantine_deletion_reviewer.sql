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
       OR execution_error IS DISTINCT FROM 'EXECUTION_INTERRUPTED'
       OR recovery_assessment IS NULL OR execution_quarantine_id IS DISTINCT FROM NEW.quarantine_id THEN
        RAISE EXCEPTION 'manual review requires a reconciled interrupted deletion execution'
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

    IF NEW.disposition = 'RETRY_APPROVED' AND recovery_assessment IS DISTINCT FROM 'PRESENT_MATCH' THEN
        RAISE EXCEPTION 'retry can only be approved when the quarantined file digest and size match'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
