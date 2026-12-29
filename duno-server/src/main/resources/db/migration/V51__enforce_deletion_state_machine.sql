-- Enforce the physical deletion state machine at the database boundary.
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

    IF NEW.status = 'DELETING' AND OLD.status IN ('QUARANTINED','DELETE_FAILED') THEN
        IF NOT EXISTS (
            SELECT 1 FROM duno_backup_quarantine_deletion_request r
             WHERE r.quarantine_id = OLD.id AND r.backup_artifact_id = OLD.backup_artifact_id
               AND r.status = 'APPROVED'
        ) OR OLD.integrity_status <> 'MATCH'
          OR OLD.last_integrity_check_at < CURRENT_TIMESTAMP - INTERVAL '24 hours'
          OR OLD.completed_at > CURRENT_TIMESTAMP - INTERVAL '30 days'
          OR NOT EXISTS (SELECT 1 FROM duno_backup_retention_reservation tr
                          WHERE tr.id = OLD.retention_reservation_id AND tr.status = 'RESERVED')
          OR EXISTS (SELECT 1 FROM duno_backup_restore_execution x
                      WHERE x.backup_artifact_id = OLD.backup_artifact_id) THEN
            RAISE EXCEPTION 'physical deletion requires an approved request and fresh eligible quarantine evidence'
                USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'DELETING' AND NEW.status = 'DELETED' THEN
        IF NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_execution e
                        WHERE e.quarantine_id = OLD.id AND e.status = 'SUCCEEDED') THEN
            RAISE EXCEPTION 'quarantine cannot be marked DELETED without successful execution evidence'
                USING ERRCODE = '23514';
        END IF;
    ELSIF OLD.status = 'DELETING' AND NEW.status = 'DELETE_FAILED' THEN
        IF NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_execution e
                        WHERE e.quarantine_id = OLD.id AND e.status = 'FAILED') THEN
            RAISE EXCEPTION 'quarantine failure state requires a failed execution record'
                USING ERRCODE = '23514';
        END IF;
    END IF;

    IF NOT (
        (OLD.status='PENDING' AND NEW.status='QUARANTINED' AND NEW.completed_at IS NOT NULL)
        OR (OLD.status='QUARANTINED' AND NEW.status IN ('RESTORING','DELETING'))
        OR (OLD.status='RESTORING' AND NEW.status='RESTORED')
        OR (OLD.status='DELETING' AND NEW.status IN ('DELETED','DELETE_FAILED'))
        OR (OLD.status='DELETE_FAILED' AND NEW.status='DELETING')
        OR (OLD.status=NEW.status AND NEW.status IN ('PENDING','RESTORING','DELETING'))
    ) THEN
        RAISE EXCEPTION 'invalid backup quarantine state transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
