CREATE TABLE duno_backup_retention_reservation (
    id BIGSERIAL PRIMARY KEY,
    backup_artifact_id BIGINT NOT NULL REFERENCES duno_backup_artifact(id),
    status VARCHAR(16) NOT NULL DEFAULT 'RESERVED',
    reserved_by BIGINT NOT NULL REFERENCES duno_user(id),
    reserved_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    released_by BIGINT REFERENCES duno_user(id),
    released_at TIMESTAMPTZ,
    CONSTRAINT ck_duno_backup_retention_reservation_status
        CHECK (status IN ('RESERVED', 'RELEASED')),
    CONSTRAINT ck_duno_backup_retention_reservation_release
        CHECK ((status = 'RESERVED' AND released_by IS NULL AND released_at IS NULL)
            OR (status = 'RELEASED' AND released_by IS NOT NULL AND released_at IS NOT NULL))
);

CREATE UNIQUE INDEX uq_duno_backup_retention_reservation_active
    ON duno_backup_retention_reservation (backup_artifact_id)
    WHERE status = 'RESERVED';
CREATE INDEX idx_duno_backup_retention_reservation_history
    ON duno_backup_retention_reservation (id DESC);

CREATE FUNCTION duno_guard_backup_retention_reservation() RETURNS trigger AS $$
DECLARE
    artifact_status VARCHAR(16);
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'backup retention reservation records cannot be deleted' USING ERRCODE = '23514';
    END IF;

    IF TG_OP = 'INSERT' THEN
        SELECT status INTO artifact_status
          FROM duno_backup_artifact
         WHERE id = NEW.backup_artifact_id
         FOR UPDATE;
        IF NOT FOUND OR artifact_status <> 'ATTESTED' THEN
            RAISE EXCEPTION 'only attested backup artifacts can be reserved' USING ERRCODE = '23514';
        END IF;
        IF EXISTS (SELECT 1 FROM duno_backup_restore_execution
                    WHERE backup_artifact_id = NEW.backup_artifact_id) THEN
            RAISE EXCEPTION 'backup artifacts with restore history cannot be reserved' USING ERRCODE = '23514';
        END IF;
        IF COALESCE((SELECT status FROM duno_backup_verification
                      WHERE backup_artifact_id = NEW.backup_artifact_id
                      ORDER BY id DESC LIMIT 1), '') <> 'MATCH' THEN
            RAISE EXCEPTION 'latest platform file verification must be MATCH' USING ERRCODE = '23514';
        END IF;
        IF COALESCE((SELECT status FROM duno_backup_archive_inspection
                      WHERE backup_artifact_id = NEW.backup_artifact_id
                      ORDER BY id DESC LIMIT 1), '') <> 'ARCHIVE_VALID' THEN
            RAISE EXCEPTION 'latest archive inspection must be ARCHIVE_VALID' USING ERRCODE = '23514';
        END IF;
        IF NEW.status <> 'RESERVED' OR NEW.released_by IS NOT NULL OR NEW.released_at IS NOT NULL THEN
            RAISE EXCEPTION 'new retention reservations must start RESERVED' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF OLD.status <> 'RESERVED' OR NEW.status <> 'RELEASED'
       OR NEW.id <> OLD.id
       OR NEW.backup_artifact_id <> OLD.backup_artifact_id
       OR NEW.reserved_by <> OLD.reserved_by
       OR NEW.reserved_at <> OLD.reserved_at
       OR NEW.released_by IS NULL OR NEW.released_at IS NULL THEN
        RAISE EXCEPTION 'retention reservation identity is immutable and only RESERVED may be released'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_retention_reservation_guard
    BEFORE INSERT OR UPDATE OR DELETE ON duno_backup_retention_reservation
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_retention_reservation();

CREATE FUNCTION duno_guard_restore_against_retention_reservation() RETURNS trigger AS $$
BEGIN
    PERFORM 1 FROM duno_backup_artifact WHERE id = NEW.backup_artifact_id FOR UPDATE;
    IF EXISTS (SELECT 1 FROM duno_backup_retention_reservation
                WHERE backup_artifact_id = NEW.backup_artifact_id AND status = 'RESERVED') THEN
        RAISE EXCEPTION 'backup artifact is reserved for retention; release the reservation before restore'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_restore_retention_guard
    BEFORE INSERT ON duno_backup_restore_execution
    FOR EACH ROW EXECUTE FUNCTION duno_guard_restore_against_retention_reservation();
