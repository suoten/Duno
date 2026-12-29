CREATE TABLE duno_backup_quarantine (
    id BIGSERIAL PRIMARY KEY,
    backup_artifact_id BIGINT NOT NULL REFERENCES duno_backup_artifact(id),
    retention_reservation_id BIGINT NOT NULL UNIQUE REFERENCES duno_backup_retention_reservation(id),
    original_storage_reference VARCHAR(512) NOT NULL,
    quarantine_relative_path VARCHAR(512) NOT NULL,
    sha256 CHAR(64) NOT NULL,
    size_bytes BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    initiated_by BIGINT NOT NULL REFERENCES duno_user(id),
    initiated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMPTZ,
    restored_by BIGINT REFERENCES duno_user(id),
    restored_at TIMESTAMPTZ,
    last_error VARCHAR(1000),
    CONSTRAINT ck_duno_backup_quarantine_status CHECK (status IN ('PENDING','QUARANTINED','RESTORING','RESTORED')),
    CONSTRAINT ck_duno_backup_quarantine_size CHECK (size_bytes > 0),
    CONSTRAINT ck_duno_backup_quarantine_paths CHECK (
        original_storage_reference LIKE 'local://%' AND quarantine_relative_path LIKE '.duno-quarantine/%'),
    CONSTRAINT ck_duno_backup_quarantine_restore CHECK (
        (status <> 'RESTORED' AND restored_by IS NULL AND restored_at IS NULL)
        OR (status = 'RESTORED' AND restored_by IS NOT NULL AND restored_at IS NOT NULL))
);
CREATE UNIQUE INDEX uq_duno_backup_quarantine_active_artifact
    ON duno_backup_quarantine (backup_artifact_id)
    WHERE status IN ('PENDING','QUARANTINED','RESTORING');
CREATE INDEX idx_duno_backup_quarantine_history ON duno_backup_quarantine (id DESC);

CREATE FUNCTION duno_guard_backup_quarantine() RETURNS trigger AS $$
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
    IF NOT ((OLD.status='PENDING' AND NEW.status='QUARANTINED')
         OR (OLD.status='QUARANTINED' AND NEW.status='RESTORING')
         OR (OLD.status='RESTORING' AND NEW.status='RESTORED')
         OR (OLD.status=NEW.status AND NEW.status IN ('PENDING','RESTORING'))) THEN
        RAISE EXCEPTION 'invalid backup quarantine state transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_duno_backup_quarantine_guard
    BEFORE INSERT OR UPDATE OR DELETE ON duno_backup_quarantine
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_quarantine();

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
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
