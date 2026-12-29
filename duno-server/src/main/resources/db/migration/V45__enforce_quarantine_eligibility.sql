CREATE OR REPLACE FUNCTION duno_guard_backup_quarantine() RETURNS trigger AS $$
DECLARE
    artifact_status VARCHAR(16);
    artifact_reference VARCHAR(512);
    artifact_sha256 CHAR(64);
    artifact_size BIGINT;
    reservation_status VARCHAR(16);
    reservation_artifact_id BIGINT;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'backup quarantine history cannot be deleted' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'INSERT' THEN
        SELECT a.status, a.storage_reference, a.sha256, a.size_bytes,
               r.status, r.backup_artifact_id
          INTO artifact_status, artifact_reference, artifact_sha256, artifact_size,
               reservation_status, reservation_artifact_id
          FROM duno_backup_artifact a
          JOIN duno_backup_retention_reservation r
            ON r.id = NEW.retention_reservation_id
         WHERE a.id = NEW.backup_artifact_id
         FOR UPDATE OF a, r;
        IF NOT FOUND OR artifact_status <> 'ATTESTED'
           OR reservation_status <> 'RESERVED'
           OR reservation_artifact_id <> NEW.backup_artifact_id
           OR artifact_reference <> NEW.original_storage_reference
           OR artifact_sha256 <> NEW.sha256 OR artifact_size <> NEW.size_bytes THEN
            RAISE EXCEPTION 'quarantine must reference the attested artifact and its active reservation'
                USING ERRCODE = '23514';
        END IF;
        IF COALESCE((SELECT v.status FROM duno_backup_verification v
                      WHERE v.backup_artifact_id = NEW.backup_artifact_id ORDER BY v.id DESC LIMIT 1), '') <> 'MATCH'
           OR COALESCE((SELECT i.status FROM duno_backup_archive_inspection i
                         WHERE i.backup_artifact_id = NEW.backup_artifact_id ORDER BY i.id DESC LIMIT 1), '') <> 'ARCHIVE_VALID' THEN
            RAISE EXCEPTION 'latest file verification and archive inspection must pass before quarantine'
                USING ERRCODE = '23514';
        END IF;
        IF EXISTS (SELECT 1 FROM duno_backup_restore_execution
                    WHERE backup_artifact_id = NEW.backup_artifact_id) THEN
            RAISE EXCEPTION 'backup artifacts with restore history cannot be quarantined' USING ERRCODE = '23514';
        END IF;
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
