-- Tighten database-side deletion approval requirements to the same minimums
-- enforced by the application, and serialize approval against file/database restore.
CREATE OR REPLACE FUNCTION duno_guard_backup_quarantine_deletion_request() RETURNS trigger AS $$
DECLARE
    quarantine_status VARCHAR(16);
    artifact_id BIGINT;
    integrity_status VARCHAR(16);
    checked_at TIMESTAMPTZ;
    quarantine_completed_at TIMESTAMPTZ;
    reservation_status VARCHAR(16);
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
           OR NEW.not_before < NEW.requested_at + INTERVAL '7 days'
           OR NOT EXISTS (SELECT 1 FROM duno_user u WHERE u.id = NEW.requested_by AND u.status = 'ACTIVE') THEN
            RAISE EXCEPTION 'quarantine is not eligible for deletion approval' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF OLD.id <> NEW.id OR OLD.quarantine_id <> NEW.quarantine_id
       OR OLD.backup_artifact_id <> NEW.backup_artifact_id
       OR OLD.requested_by <> NEW.requested_by OR OLD.requested_at <> NEW.requested_at
       OR OLD.not_before <> NEW.not_before THEN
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
           OR NEW.cancelled_by IS NOT NULL OR NEW.cancelled_at IS NOT NULL THEN
            RAISE EXCEPTION 'deletion approval requires a distinct active operator and fresh eligible quarantine'
                USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'PENDING' AND NEW.status = 'CANCELLED' THEN
        IF NEW.approved_by IS NOT NULL OR NEW.approved_at IS NOT NULL
           OR NEW.cancelled_by IS NULL OR NEW.cancelled_at IS NULL THEN
            RAISE EXCEPTION 'invalid deletion cancellation evidence' USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'invalid deletion approval state transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- Existing database restore guard is attached by V39; replace its function in place.
CREATE OR REPLACE FUNCTION duno_guard_restore_against_retention_reservation() RETURNS trigger AS $$
BEGIN
    PERFORM 1 FROM duno_backup_artifact WHERE id = NEW.backup_artifact_id FOR UPDATE;
    IF EXISTS (SELECT 1 FROM duno_backup_retention_reservation
                WHERE backup_artifact_id = NEW.backup_artifact_id AND status = 'RESERVED') THEN
        RAISE EXCEPTION 'backup artifact is reserved for retention; release the reservation before restore'
            USING ERRCODE = '23514';
    END IF;
    IF EXISTS (SELECT 1 FROM duno_backup_quarantine
                WHERE backup_artifact_id = NEW.backup_artifact_id
                  AND status IN ('PENDING','QUARANTINED','RESTORING')) THEN
        RAISE EXCEPTION 'backup artifact file is quarantined or changing state; restore is blocked'
            USING ERRCODE = '23514';
    END IF;
    IF EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_request
                WHERE backup_artifact_id = NEW.backup_artifact_id AND status = 'APPROVED') THEN
        RAISE EXCEPTION 'backup artifact has an approved physical deletion request; restore is blocked'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION duno_guard_quarantine_restore_after_deletion_approval() RETURNS trigger AS $$
BEGIN
    IF OLD.status = 'QUARANTINED' AND NEW.status = 'RESTORING'
       AND EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_request
                    WHERE quarantine_id = OLD.id AND status = 'APPROVED') THEN
        RAISE EXCEPTION 'quarantine has an approved physical deletion request; file restore is blocked'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_quarantine_deletion_restore_guard
    BEFORE UPDATE ON duno_backup_quarantine
    FOR EACH ROW EXECUTE FUNCTION duno_guard_quarantine_restore_after_deletion_approval();
