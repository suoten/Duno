-- Distinguish an approved deletion from a physically completed deletion.
ALTER TABLE duno_backup_quarantine_deletion_request
    ADD COLUMN executed_at TIMESTAMPTZ,
    ADD COLUMN executed_execution_id BIGINT UNIQUE
        REFERENCES duno_backup_quarantine_deletion_execution(id);

ALTER TABLE duno_backup_quarantine_deletion_request
    DROP CONSTRAINT ck_duno_backup_quarantine_deletion_status,
    DROP CONSTRAINT ck_duno_backup_quarantine_deletion_approval;

ALTER TABLE duno_backup_quarantine_deletion_request
    ADD CONSTRAINT ck_duno_backup_quarantine_deletion_status
        CHECK (status IN ('PENDING', 'APPROVED', 'CANCELLED', 'EXECUTED')),
    ADD CONSTRAINT ck_duno_backup_quarantine_deletion_approval
        CHECK (
            (status = 'PENDING' AND approved_by IS NULL AND approved_at IS NULL
                AND cancelled_by IS NULL AND cancelled_at IS NULL
                AND executed_at IS NULL AND executed_execution_id IS NULL)
            OR (status = 'APPROVED' AND approved_by IS NOT NULL AND approved_at IS NOT NULL
                AND approved_by <> requested_by AND cancelled_by IS NULL AND cancelled_at IS NULL
                AND executed_at IS NULL AND executed_execution_id IS NULL)
            OR (status = 'CANCELLED' AND approved_by IS NULL AND approved_at IS NULL
                AND cancelled_by IS NOT NULL AND cancelled_at IS NOT NULL
                AND executed_at IS NULL AND executed_execution_id IS NULL)
            OR (status = 'EXECUTED' AND approved_by IS NOT NULL AND approved_at IS NOT NULL
                AND approved_by <> requested_by AND cancelled_by IS NULL AND cancelled_at IS NULL
                AND executed_at IS NOT NULL AND executed_execution_id IS NOT NULL)
        );

CREATE OR REPLACE FUNCTION duno_guard_backup_quarantine_deletion_request() RETURNS trigger AS $$
DECLARE
    quarantine_status VARCHAR(16);
    artifact_id BIGINT;
    integrity_status VARCHAR(16);
    checked_at TIMESTAMPTZ;
    quarantine_completed_at TIMESTAMPTZ;
    reservation_status VARCHAR(16);
    execution_matches BOOLEAN;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'backup quarantine deletion approval history cannot be deleted'
            USING ERRCODE = '23514';
    END IF;

    SELECT q.status, q.backup_artifact_id, q.integrity_status, q.last_integrity_check_at,
           q.completed_at, r.status
      INTO quarantine_status, artifact_id, integrity_status, checked_at,
           quarantine_completed_at, reservation_status
      FROM duno_backup_quarantine q
      JOIN duno_backup_retention_reservation r ON r.id = q.retention_reservation_id
     WHERE q.id = CASE WHEN TG_OP = 'INSERT' THEN NEW.quarantine_id ELSE OLD.quarantine_id END
     FOR UPDATE OF q, r;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'quarantine record or retention reservation is missing' USING ERRCODE = '23514';
    END IF;

    IF TG_OP = 'INSERT' THEN
        IF quarantine_status <> 'QUARANTINED'
           OR artifact_id <> NEW.backup_artifact_id OR reservation_status <> 'RESERVED'
           OR integrity_status <> 'MATCH' OR checked_at < CURRENT_TIMESTAMP - INTERVAL '24 hours'
           OR quarantine_completed_at > CURRENT_TIMESTAMP - INTERVAL '30 days'
           OR EXISTS (SELECT 1 FROM duno_backup_restore_execution x
                       WHERE x.backup_artifact_id = NEW.backup_artifact_id)
           OR NEW.status <> 'PENDING' OR NEW.approved_by IS NOT NULL OR NEW.approved_at IS NOT NULL
           OR NEW.cancelled_by IS NOT NULL OR NEW.cancelled_at IS NOT NULL
           OR NEW.executed_at IS NOT NULL OR NEW.executed_execution_id IS NOT NULL
           OR NEW.not_before < NEW.requested_at + INTERVAL '7 days'
           OR NOT EXISTS (SELECT 1 FROM duno_user u WHERE u.id = NEW.requested_by AND u.status = 'ACTIVE') THEN
            RAISE EXCEPTION 'quarantine is not eligible for deletion approval' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF OLD.id <> NEW.id OR OLD.quarantine_id <> NEW.quarantine_id
       OR OLD.backup_artifact_id <> NEW.backup_artifact_id
       OR OLD.requested_by <> NEW.requested_by OR OLD.requested_at <> NEW.requested_at
       OR OLD.not_before <> NEW.not_before OR OLD.evaluation_id IS DISTINCT FROM NEW.evaluation_id THEN
        RAISE EXCEPTION 'deletion request identity and cooling period are immutable' USING ERRCODE = '23514';
    END IF;

    IF OLD.status = 'PENDING' AND NEW.status = 'APPROVED' THEN
        IF quarantine_status <> 'QUARANTINED' OR artifact_id <> NEW.backup_artifact_id
           OR reservation_status <> 'RESERVED' OR integrity_status <> 'MATCH'
           OR checked_at < CURRENT_TIMESTAMP - INTERVAL '24 hours'
           OR quarantine_completed_at > CURRENT_TIMESTAMP - INTERVAL '30 days'
           OR EXISTS (SELECT 1 FROM duno_backup_restore_execution x
                       WHERE x.backup_artifact_id = NEW.backup_artifact_id)
           OR NEW.approved_by IS NULL OR NEW.approved_by = OLD.requested_by
           OR NEW.approved_at IS NULL OR NEW.approved_at < OLD.not_before
           OR NOT EXISTS (SELECT 1 FROM duno_user u WHERE u.id = NEW.approved_by AND u.status = 'ACTIVE')
           OR NEW.cancelled_by IS NOT NULL OR NEW.cancelled_at IS NOT NULL
           OR NEW.executed_at IS NOT NULL OR NEW.executed_execution_id IS NOT NULL THEN
            RAISE EXCEPTION 'deletion approval requires a distinct active operator and fresh eligible quarantine'
                USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'PENDING' AND NEW.status = 'CANCELLED' THEN
        IF NEW.approved_by IS NOT NULL OR NEW.approved_at IS NOT NULL
           OR NEW.cancelled_by IS NULL OR NEW.cancelled_at IS NULL
           OR NEW.executed_at IS NOT NULL OR NEW.executed_execution_id IS NOT NULL THEN
            RAISE EXCEPTION 'invalid deletion cancellation evidence' USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'APPROVED' AND NEW.status = 'EXECUTED' THEN
        SELECT EXISTS (
            SELECT 1 FROM duno_backup_quarantine_deletion_execution x
             WHERE x.id = NEW.executed_execution_id
               AND x.deletion_request_id = NEW.id
               AND x.quarantine_id = NEW.quarantine_id
               AND x.backup_artifact_id = NEW.backup_artifact_id
               AND x.status = 'SUCCEEDED'
               AND x.completed_at IS NOT NULL
        ) INTO execution_matches;
        IF quarantine_status IS DISTINCT FROM 'DELETED'
           OR reservation_status IS DISTINCT FROM 'RELEASED'
           OR NEW.approved_by IS DISTINCT FROM OLD.approved_by
           OR NEW.approved_at IS DISTINCT FROM OLD.approved_at
           OR NEW.cancelled_by IS NOT NULL OR NEW.cancelled_at IS NOT NULL
           OR NEW.executed_at IS NULL OR NEW.executed_at > CURRENT_TIMESTAMP
           OR NOT execution_matches THEN
            RAISE EXCEPTION 'deletion request can become EXECUTED only after its matching execution succeeded and reservation was released'
                USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'invalid deletion approval state transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
