CREATE TABLE duno_backup_quarantine_deletion_review (
    id BIGSERIAL PRIMARY KEY,
    deletion_execution_id BIGINT NOT NULL UNIQUE
        REFERENCES duno_backup_quarantine_deletion_execution(id),
    quarantine_id BIGINT NOT NULL REFERENCES duno_backup_quarantine(id),
    disposition VARCHAR(24) NOT NULL,
    reason VARCHAR(500) NOT NULL,
    reviewed_by BIGINT NOT NULL REFERENCES duno_user(id),
    reviewed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_duno_backup_quarantine_delete_review_disposition
        CHECK (disposition IN ('RETRY_APPROVED', 'ESCALATED')),
    CONSTRAINT ck_duno_backup_quarantine_delete_review_reason
        CHECK (length(btrim(reason)) BETWEEN 1 AND 500)
);

CREATE FUNCTION duno_guard_backup_quarantine_deletion_review() RETURNS trigger AS $$
DECLARE
    execution_status VARCHAR(16);
    execution_error VARCHAR(64);
    recovery_assessment VARCHAR(24);
    execution_quarantine_id BIGINT;
    execution_actor BIGINT;
    request_actor BIGINT;
    approval_actor BIGINT;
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
    IF execution_status <> 'FAILED' OR execution_error <> 'EXECUTION_INTERRUPTED'
       OR recovery_assessment IS NULL OR execution_quarantine_id <> NEW.quarantine_id THEN
        RAISE EXCEPTION 'manual review requires a reconciled interrupted deletion execution'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.reviewed_by IN (execution_actor, request_actor, approval_actor) THEN
        RAISE EXCEPTION 'manual reviewer must be independent of executor, requester and approver'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.disposition = 'RETRY_APPROVED' AND recovery_assessment <> 'PRESENT_MATCH' THEN
        RAISE EXCEPTION 'retry can only be approved when the quarantined file digest and size match'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_quarantine_deletion_review_guard
    BEFORE INSERT OR UPDATE OR DELETE ON duno_backup_quarantine_deletion_review
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_quarantine_deletion_review();

CREATE INDEX idx_duno_backup_quarantine_deletion_review_history
    ON duno_backup_quarantine_deletion_review(id DESC);
