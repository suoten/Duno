-- A verified staged-file restore must also return the database workflow to a usable,
-- auditable quarantine state. Preserve the original requester and approver evidence.
ALTER TABLE duno_backup_quarantine_deletion_request
    DROP CONSTRAINT ck_duno_backup_quarantine_deletion_approval;
ALTER TABLE duno_backup_quarantine_deletion_request
    ADD CONSTRAINT ck_duno_backup_quarantine_deletion_approval CHECK (
        (status = 'PENDING' AND approved_by IS NULL AND approved_at IS NULL
            AND cancelled_by IS NULL AND cancelled_at IS NULL
            AND executed_at IS NULL AND executed_execution_id IS NULL)
        OR (status = 'APPROVED' AND approved_by IS NOT NULL AND approved_at IS NOT NULL
            AND approved_by <> requested_by AND cancelled_by IS NULL AND cancelled_at IS NULL
            AND executed_at IS NULL AND executed_execution_id IS NULL)
        OR (status = 'CANCELLED' AND cancelled_by IS NOT NULL AND cancelled_at IS NOT NULL
            AND executed_at IS NULL AND executed_execution_id IS NULL
            AND ((approved_by IS NULL AND approved_at IS NULL)
                 OR (approved_by IS NOT NULL AND approved_at IS NOT NULL
                     AND approved_by <> requested_by)))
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
    reviewed_restore_matches BOOLEAN;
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
            RAISE EXCEPTION 'invalid pending deletion cancellation evidence' USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'APPROVED' AND NEW.status = 'CANCELLED' THEN
        SELECT EXISTS (
            SELECT 1
              FROM duno_backup_quarantine_deletion_execution e
              JOIN duno_backup_quarantine_deletion_review rv ON rv.deletion_execution_id = e.id
             WHERE e.deletion_request_id = OLD.id AND e.quarantine_id = OLD.quarantine_id
               AND e.status = 'FAILED' AND e.error_code = 'EXECUTION_INTERRUPTED'
               AND e.recovery_assessment = 'STAGED_MATCH'
               AND rv.disposition = 'RESTORE_STAGED' AND rv.reviewed_by = NEW.cancelled_by
               AND e.id = (SELECT MAX(latest.id)
                             FROM duno_backup_quarantine_deletion_execution latest
                            WHERE latest.quarantine_id = e.quarantine_id)
        ) INTO reviewed_restore_matches;
        IF quarantine_status IS DISTINCT FROM 'QUARANTINED'
           OR artifact_id IS DISTINCT FROM NEW.backup_artifact_id
           OR reservation_status IS DISTINCT FROM 'RESERVED'
           OR NEW.approved_by IS DISTINCT FROM OLD.approved_by
           OR NEW.approved_at IS DISTINCT FROM OLD.approved_at
           OR NEW.cancelled_by IS NULL OR NEW.cancelled_at IS NULL
           OR NEW.executed_at IS NOT NULL OR NEW.executed_execution_id IS NOT NULL
           OR NOT EXISTS (SELECT 1 FROM duno_user u WHERE u.id = NEW.cancelled_by AND u.status = 'ACTIVE')
           OR NOT reviewed_restore_matches THEN
            RAISE EXCEPTION 'approved deletion can be cancelled only by the independent reviewer after verified staged restoration'
                USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'APPROVED' AND NEW.status = 'EXECUTED' THEN
        SELECT EXISTS (
            SELECT 1 FROM duno_backup_quarantine_deletion_execution x
             WHERE x.id = NEW.executed_execution_id
               AND x.deletion_request_id = NEW.id
               AND x.quarantine_id = NEW.quarantine_id
               AND x.backup_artifact_id = NEW.backup_artifact_id
               AND x.status = 'SUCCEEDED' AND x.completed_at IS NOT NULL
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

CREATE OR REPLACE FUNCTION duno_guard_backup_quarantine() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'backup quarantine history cannot be deleted' USING ERRCODE = '23514';
    END IF;
    IF OLD.id <> NEW.id OR OLD.backup_artifact_id <> NEW.backup_artifact_id
       OR OLD.retention_reservation_id <> NEW.retention_reservation_id
       OR OLD.original_storage_reference <> NEW.original_storage_reference
       OR OLD.quarantine_relative_path <> NEW.quarantine_relative_path
       OR OLD.sha256 <> NEW.sha256 OR OLD.size_bytes <> NEW.size_bytes
       OR OLD.initiated_by <> NEW.initiated_by OR OLD.initiated_at <> NEW.initiated_at THEN
        RAISE EXCEPTION 'quarantine identity and file manifest are immutable' USING ERRCODE = '23514';
    END IF;
    IF OLD.status <> 'PENDING' AND NEW.completed_at IS DISTINCT FROM OLD.completed_at THEN
        RAISE EXCEPTION 'quarantine completion timestamp is immutable' USING ERRCODE = '23514';
    END IF;
    IF NOT (
        (OLD.status='PENDING' AND NEW.status='QUARANTINED' AND NEW.completed_at IS NOT NULL)
        OR (OLD.status='QUARANTINED' AND NEW.status IN ('RESTORING','DELETING'))
        OR (OLD.status='RESTORING' AND NEW.status='RESTORED')
        OR (OLD.status='DELETING' AND NEW.status IN ('DELETED','DELETE_FAILED'))
        OR (OLD.status='DELETE_FAILED' AND NEW.status='DELETING')
        OR (OLD.status='DELETE_FAILED' AND NEW.status='QUARANTINED'
            AND EXISTS (
                SELECT 1
                  FROM duno_backup_quarantine_deletion_execution e
                  JOIN duno_backup_quarantine_deletion_review rv ON rv.deletion_execution_id = e.id
                 WHERE e.quarantine_id = OLD.id AND e.status = 'FAILED'
                   AND e.error_code = 'EXECUTION_INTERRUPTED'
                   AND e.recovery_assessment = 'STAGED_MATCH'
                   AND rv.disposition = 'RESTORE_STAGED'
                   AND e.id = (SELECT MAX(latest.id)
                                 FROM duno_backup_quarantine_deletion_execution latest
                                WHERE latest.quarantine_id = OLD.id)
            ))
        OR (OLD.status=NEW.status AND NEW.status IN ('PENDING','RESTORING','DELETING'))
    ) THEN
        RAISE EXCEPTION 'invalid backup quarantine state transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION duno_assert_backup_quarantine_deletion_consistency() RETURNS trigger AS $$
DECLARE
    target_quarantine_id BIGINT;
    latest_execution_id BIGINT;
    latest_execution_status VARCHAR(16);
    latest_request_id BIGINT;
    quarantine_status VARCHAR(16);
    reservation_status VARCHAR(16);
    request_status VARCHAR(16);
    executed_execution_id BIGINT;
    reviewed_restore BOOLEAN;
BEGIN
    IF TG_TABLE_NAME = 'duno_backup_quarantine_deletion_execution'
       OR TG_TABLE_NAME = 'duno_backup_quarantine_deletion_request' THEN
        target_quarantine_id := NEW.quarantine_id;
    ELSIF TG_TABLE_NAME = 'duno_backup_quarantine' THEN
        target_quarantine_id := NEW.id;
    ELSIF TG_TABLE_NAME = 'duno_backup_retention_reservation' THEN
        SELECT id INTO target_quarantine_id
          FROM duno_backup_quarantine
         WHERE retention_reservation_id = NEW.id
           AND status IN ('DELETING', 'DELETE_FAILED', 'DELETED')
         ORDER BY id DESC LIMIT 1;
        IF target_quarantine_id IS NULL THEN RETURN NULL; END IF;
    ELSE
        RAISE EXCEPTION 'unsupported deletion consistency trigger table: %', TG_TABLE_NAME
            USING ERRCODE = '23514';
    END IF;

    SELECT e.id, e.status, e.deletion_request_id,
           q.status, r.status, dr.status, dr.executed_execution_id
      INTO latest_execution_id, latest_execution_status, latest_request_id,
           quarantine_status, reservation_status, request_status, executed_execution_id
      FROM duno_backup_quarantine q
      JOIN duno_backup_retention_reservation r ON r.id = q.retention_reservation_id
      JOIN LATERAL (
          SELECT x.id, x.status, x.deletion_request_id
            FROM duno_backup_quarantine_deletion_execution x
           WHERE x.quarantine_id = q.id
           ORDER BY x.id DESC LIMIT 1
      ) e ON TRUE
      JOIN duno_backup_quarantine_deletion_request dr
        ON dr.id = e.deletion_request_id AND dr.quarantine_id = q.id
     WHERE q.id = target_quarantine_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'deletion workflow is missing its execution, request, quarantine or reservation'
            USING ERRCODE = '23514';
    END IF;

    IF latest_execution_status = 'PREPARING' THEN
        IF quarantine_status <> 'DELETING' OR reservation_status <> 'RESERVED'
           OR request_status <> 'APPROVED' OR executed_execution_id IS NOT NULL THEN
            RAISE EXCEPTION 'PREPARING deletion requires DELETING quarantine, RESERVED reservation and APPROVED request'
                USING ERRCODE = '23514';
        END IF;
    ELSIF latest_execution_status = 'FAILED' THEN
        SELECT EXISTS (
            SELECT 1 FROM duno_backup_quarantine_deletion_review rv
             WHERE rv.deletion_execution_id = latest_execution_id
               AND rv.disposition = 'RESTORE_STAGED'
               AND rv.reviewed_by = (SELECT cancelled_by
                                       FROM duno_backup_quarantine_deletion_request
                                      WHERE id = latest_request_id)
        ) INTO reviewed_restore;
        IF NOT (
            (quarantine_status = 'DELETE_FAILED' AND reservation_status = 'RESERVED'
                AND request_status = 'APPROVED' AND executed_execution_id IS NULL)
            OR (quarantine_status = 'QUARANTINED' AND reservation_status = 'RESERVED'
                AND request_status = 'CANCELLED' AND executed_execution_id IS NULL
                AND reviewed_restore)
        ) THEN
            RAISE EXCEPTION 'FAILED deletion requires DELETE_FAILED state or verified reviewed restoration'
                USING ERRCODE = '23514';
        END IF;
    ELSIF latest_execution_status = 'SUCCEEDED' THEN
        IF quarantine_status <> 'DELETED' OR reservation_status <> 'RELEASED'
           OR request_status <> 'EXECUTED' OR executed_execution_id IS DISTINCT FROM latest_execution_id THEN
            RAISE EXCEPTION 'SUCCEEDED deletion requires DELETED quarantine, RELEASED reservation and matching EXECUTED request'
                USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'unknown deletion execution state: %', latest_execution_status
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER trg_duno_delete_consistency_quarantine ON duno_backup_quarantine;
CREATE CONSTRAINT TRIGGER trg_duno_delete_consistency_quarantine
    AFTER UPDATE ON duno_backup_quarantine
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN (NEW.status IN ('DELETING', 'DELETE_FAILED', 'DELETED')
          OR (OLD.status = 'DELETE_FAILED' AND NEW.status = 'QUARANTINED'))
    EXECUTE FUNCTION duno_assert_backup_quarantine_deletion_consistency();

DROP TRIGGER trg_duno_delete_consistency_request ON duno_backup_quarantine_deletion_request;
CREATE CONSTRAINT TRIGGER trg_duno_delete_consistency_request
    AFTER UPDATE ON duno_backup_quarantine_deletion_request
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN (NEW.status = 'EXECUTED'
          OR (OLD.status = 'APPROVED' AND NEW.status = 'CANCELLED'))
    EXECUTE FUNCTION duno_assert_backup_quarantine_deletion_consistency();
