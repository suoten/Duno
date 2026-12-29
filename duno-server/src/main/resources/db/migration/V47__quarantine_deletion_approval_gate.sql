CREATE TABLE duno_backup_quarantine_deletion_request (
    id BIGSERIAL PRIMARY KEY,
    quarantine_id BIGINT NOT NULL REFERENCES duno_backup_quarantine(id),
    backup_artifact_id BIGINT NOT NULL REFERENCES duno_backup_artifact(id),
    requested_by BIGINT NOT NULL REFERENCES duno_user(id),
    requested_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    not_before TIMESTAMPTZ NOT NULL,
    status VARCHAR(16) NOT NULL,
    approved_by BIGINT REFERENCES duno_user(id),
    approved_at TIMESTAMPTZ,
    cancelled_by BIGINT REFERENCES duno_user(id),
    cancelled_at TIMESTAMPTZ,
    CONSTRAINT ck_duno_backup_quarantine_deletion_status
        CHECK (status IN ('PENDING', 'APPROVED', 'CANCELLED')),
    CONSTRAINT ck_duno_backup_quarantine_deletion_approval
        CHECK (
            (status = 'PENDING' AND approved_by IS NULL AND approved_at IS NULL
                AND cancelled_by IS NULL AND cancelled_at IS NULL)
            OR (status = 'APPROVED' AND approved_by IS NOT NULL AND approved_at IS NOT NULL
                AND approved_by <> requested_by AND cancelled_by IS NULL AND cancelled_at IS NULL)
            OR (status = 'CANCELLED' AND approved_by IS NULL AND approved_at IS NULL
                AND cancelled_by IS NOT NULL AND cancelled_at IS NOT NULL)
        ),
    CONSTRAINT ck_duno_backup_quarantine_deletion_not_before
        CHECK (not_before > requested_at)
);
CREATE UNIQUE INDEX uq_duno_backup_quarantine_deletion_active
    ON duno_backup_quarantine_deletion_request(quarantine_id)
    WHERE status IN ('PENDING', 'APPROVED');
CREATE INDEX idx_duno_backup_quarantine_deletion_history
    ON duno_backup_quarantine_deletion_request(id DESC);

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
    IF TG_OP = 'INSERT' THEN
        SELECT q.status, q.backup_artifact_id, q.integrity_status, q.last_integrity_check_at,
               q.completed_at, r.status
          INTO quarantine_status, artifact_id, integrity_status, checked_at, quarantine_completed_at,
               reservation_status
          FROM duno_backup_quarantine q
          JOIN duno_backup_retention_reservation r ON r.id = q.retention_reservation_id
         WHERE q.id = NEW.quarantine_id
         FOR UPDATE OF q, r;
        IF NOT FOUND OR quarantine_status <> 'QUARANTINED'
           OR artifact_id <> NEW.backup_artifact_id OR reservation_status <> 'RESERVED'
           OR integrity_status <> 'MATCH' OR checked_at < CURRENT_TIMESTAMP - INTERVAL '7 days'
           OR quarantine_completed_at > CURRENT_TIMESTAMP - INTERVAL '1 day'
           OR EXISTS (SELECT 1 FROM duno_backup_restore_execution x
                       WHERE x.backup_artifact_id = NEW.backup_artifact_id)
           OR NEW.status <> 'PENDING' OR NEW.approved_by IS NOT NULL OR NEW.approved_at IS NOT NULL
           OR NEW.cancelled_by IS NOT NULL OR NEW.cancelled_at IS NOT NULL
           OR NEW.not_before <= NEW.requested_at THEN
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
    IF NOT ((OLD.status = 'PENDING' AND NEW.status = 'APPROVED'
                AND NEW.approved_by IS NOT NULL AND NEW.approved_by <> OLD.requested_by
                AND NEW.approved_at IS NOT NULL AND NEW.approved_at >= OLD.not_before
                AND NEW.cancelled_by IS NULL AND NEW.cancelled_at IS NULL)
         OR (OLD.status = 'PENDING' AND NEW.status = 'CANCELLED'
                AND NEW.approved_by IS NULL AND NEW.approved_at IS NULL
                AND NEW.cancelled_by IS NOT NULL AND NEW.cancelled_at IS NOT NULL)) THEN
        RAISE EXCEPTION 'invalid deletion approval state transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_quarantine_deletion_guard
    BEFORE INSERT OR UPDATE OR DELETE ON duno_backup_quarantine_deletion_request
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_quarantine_deletion_request();

CREATE OR REPLACE FUNCTION duno_guard_restore_against_approved_quarantine_deletion() RETURNS trigger AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_request
                WHERE backup_artifact_id = NEW.backup_artifact_id AND status = 'APPROVED') THEN
        RAISE EXCEPTION 'backup artifact has an approved physical deletion request; restore is blocked'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
