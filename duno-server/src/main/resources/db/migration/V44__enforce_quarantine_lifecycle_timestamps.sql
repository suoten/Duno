ALTER TABLE duno_backup_quarantine
    ADD CONSTRAINT ck_duno_backup_quarantine_timestamps CHECK (
        (status = 'PENDING' AND completed_at IS NULL AND restored_by IS NULL AND restored_at IS NULL)
        OR (status IN ('QUARANTINED', 'RESTORING') AND completed_at IS NOT NULL
            AND restored_by IS NULL AND restored_at IS NULL)
        OR (status = 'RESTORED' AND completed_at IS NOT NULL
            AND restored_by IS NOT NULL AND restored_at IS NOT NULL)
    );

CREATE OR REPLACE FUNCTION duno_guard_backup_quarantine() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'backup quarantine history cannot be deleted' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' OR NEW.completed_at IS NOT NULL
           OR NEW.restored_by IS NOT NULL OR NEW.restored_at IS NOT NULL THEN
            RAISE EXCEPTION 'new quarantine records must start PENDING' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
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
    IF NOT ((OLD.status='PENDING' AND NEW.status='QUARANTINED' AND NEW.completed_at IS NOT NULL)
         OR (OLD.status='QUARANTINED' AND NEW.status='RESTORING')
         OR (OLD.status='RESTORING' AND NEW.status='RESTORED')
         OR (OLD.status=NEW.status AND NEW.status IN ('PENDING','RESTORING'))) THEN
        RAISE EXCEPTION 'invalid backup quarantine state transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
