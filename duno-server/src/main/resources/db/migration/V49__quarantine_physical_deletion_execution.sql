-- A physical delete is a separately audited execution, not a side effect of approval.
ALTER TABLE duno_backup_quarantine DROP CONSTRAINT ck_duno_backup_quarantine_status;
ALTER TABLE duno_backup_quarantine ADD CONSTRAINT ck_duno_backup_quarantine_status
    CHECK (status IN ('PENDING','QUARANTINED','RESTORING','RESTORED','DELETING','DELETED','DELETE_FAILED'));
ALTER TABLE duno_backup_quarantine DROP CONSTRAINT ck_duno_backup_quarantine_timestamps;
ALTER TABLE duno_backup_quarantine ADD CONSTRAINT ck_duno_backup_quarantine_timestamps CHECK (
    (status = 'PENDING' AND completed_at IS NULL AND restored_by IS NULL AND restored_at IS NULL)
    OR (status IN ('QUARANTINED','RESTORING','DELETING','DELETE_FAILED')
        AND completed_at IS NOT NULL AND restored_by IS NULL AND restored_at IS NULL)
    OR (status = 'RESTORED' AND completed_at IS NOT NULL
        AND restored_by IS NOT NULL AND restored_at IS NOT NULL)
    OR (status = 'DELETED' AND completed_at IS NOT NULL
        AND restored_by IS NULL AND restored_at IS NULL)
);
DROP INDEX uq_duno_backup_quarantine_active_artifact;
CREATE UNIQUE INDEX uq_duno_backup_quarantine_active_artifact
    ON duno_backup_quarantine (backup_artifact_id)
    WHERE status IN ('PENDING','QUARANTINED','RESTORING','DELETING','DELETE_FAILED');

CREATE TABLE duno_backup_quarantine_deletion_execution (
    id BIGSERIAL PRIMARY KEY,
    deletion_request_id BIGINT NOT NULL REFERENCES duno_backup_quarantine_deletion_request(id),
    quarantine_id BIGINT NOT NULL REFERENCES duno_backup_quarantine(id),
    backup_artifact_id BIGINT NOT NULL REFERENCES duno_backup_artifact(id),
    status VARCHAR(16) NOT NULL,
    verified_sha256 CHAR(64) NOT NULL,
    verified_size_bytes BIGINT NOT NULL CHECK (verified_size_bytes > 0),
    started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMPTZ,
    executed_by BIGINT NOT NULL REFERENCES duno_user(id),
    error_code VARCHAR(64),
    CONSTRAINT ck_duno_backup_quarantine_delete_exec_status
        CHECK (status IN ('PREPARING','SUCCEEDED','FAILED')),
    CONSTRAINT ck_duno_backup_quarantine_delete_exec_terminal
        CHECK ((status = 'PREPARING' AND completed_at IS NULL AND error_code IS NULL)
            OR (status = 'SUCCEEDED' AND completed_at IS NOT NULL AND error_code IS NULL)
            OR (status = 'FAILED' AND completed_at IS NOT NULL AND error_code IS NOT NULL))
);
CREATE INDEX idx_duno_backup_quarantine_delete_exec_history
    ON duno_backup_quarantine_deletion_execution(id DESC);
CREATE INDEX idx_duno_backup_quarantine_delete_exec_pending
    ON duno_backup_quarantine_deletion_execution(started_at)
    WHERE status = 'PREPARING';

CREATE FUNCTION duno_guard_backup_quarantine_deletion_execution() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'physical deletion execution history cannot be deleted' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PREPARING' OR NEW.completed_at IS NOT NULL OR NEW.error_code IS NOT NULL
           OR NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_request r
                           WHERE r.id = NEW.deletion_request_id AND r.quarantine_id = NEW.quarantine_id
                             AND r.backup_artifact_id = NEW.backup_artifact_id AND r.status = 'APPROVED')
           OR NOT EXISTS (SELECT 1 FROM duno_backup_quarantine q
                           WHERE q.id = NEW.quarantine_id AND q.backup_artifact_id = NEW.backup_artifact_id
                             AND q.status = 'DELETING') THEN
            RAISE EXCEPTION 'deletion execution requires an approved request and DELETING quarantine'
                USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF OLD.id <> NEW.id OR OLD.deletion_request_id <> NEW.deletion_request_id
       OR OLD.quarantine_id <> NEW.quarantine_id OR OLD.backup_artifact_id <> NEW.backup_artifact_id
       OR OLD.verified_sha256 <> NEW.verified_sha256
       OR OLD.verified_size_bytes <> NEW.verified_size_bytes
       OR OLD.started_at <> NEW.started_at OR OLD.executed_by <> NEW.executed_by
       OR OLD.status <> 'PREPARING'
       OR NEW.status NOT IN ('SUCCEEDED','FAILED')
       OR NEW.completed_at IS NULL
       OR (NEW.status = 'SUCCEEDED' AND NEW.error_code IS NOT NULL)
       OR (NEW.status = 'FAILED' AND NEW.error_code IS NULL) THEN
        RAISE EXCEPTION 'deletion execution evidence is immutable and only terminal transition is allowed'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_duno_backup_quarantine_delete_exec_guard
    BEFORE INSERT OR UPDATE OR DELETE ON duno_backup_quarantine_deletion_execution
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_quarantine_deletion_execution();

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
        OR (OLD.status=NEW.status AND NEW.status IN ('PENDING','RESTORING','DELETING'))
    ) THEN
        RAISE EXCEPTION 'invalid backup quarantine state transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION duno_guard_backup_retention_reservation() RETURNS trigger AS $$
DECLARE
    artifact_status VARCHAR(16);
    artifact_created_at TIMESTAMPTZ;
    artifact_kind VARCHAR(32);
    newer_count BIGINT;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'backup retention reservation records cannot be deleted' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'INSERT' THEN
        RAISE EXCEPTION 'retention reservations must be created through the guarded reservation workflow'
            USING ERRCODE = '23514';
    END IF;
    IF OLD.status <> 'RESERVED' OR NEW.status <> 'RELEASED'
       OR NEW.id <> OLD.id OR NEW.backup_artifact_id <> OLD.backup_artifact_id
       OR NEW.reserved_by <> OLD.reserved_by OR NEW.reserved_at <> OLD.reserved_at
       OR NEW.minimum_age_days IS DISTINCT FROM OLD.minimum_age_days
       OR NEW.retain_latest_per_kind IS DISTINCT FROM OLD.retain_latest_per_kind
       OR NEW.policy_source IS DISTINCT FROM OLD.policy_source
       OR NEW.released_by IS NULL OR NEW.released_at IS NULL THEN
        RAISE EXCEPTION 'retention reservation identity and policy are immutable; only RESERVED may be released'
            USING ERRCODE = '23514';
    END IF;
    IF EXISTS (SELECT 1 FROM duno_backup_quarantine
                WHERE retention_reservation_id = OLD.id
                  AND status IN ('PENDING','QUARANTINED','RESTORING','DELETING','DELETE_FAILED')) THEN
        RAISE EXCEPTION 'retention reservation cannot be released while its backup is quarantined or changing state'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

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
                  AND status IN ('PENDING','QUARANTINED','RESTORING','DELETING','DELETE_FAILED','DELETED')) THEN
        RAISE EXCEPTION 'backup artifact is quarantined, deleted, or changing state; restore is blocked'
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
