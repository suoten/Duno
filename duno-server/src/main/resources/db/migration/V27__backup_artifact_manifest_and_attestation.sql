CREATE TABLE duno_backup_artifact (
    id BIGSERIAL PRIMARY KEY,
    storage_reference VARCHAR(512) NOT NULL,
    sha256 CHAR(64) NOT NULL,
    size_bytes BIGINT NOT NULL,
    backup_kind VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'REGISTERED',
    created_by BIGINT NOT NULL REFERENCES duno_user(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    attested_by BIGINT REFERENCES duno_user(id),
    attested_at TIMESTAMPTZ,
    observed_sha256 CHAR(64),
    observed_size_bytes BIGINT,
    CONSTRAINT ck_duno_backup_artifact_sha256 CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_duno_backup_artifact_size CHECK (size_bytes > 0),
    CONSTRAINT ck_duno_backup_artifact_kind CHECK (backup_kind IN ('FULL', 'INCREMENTAL', 'SNAPSHOT')),
    CONSTRAINT ck_duno_backup_artifact_status CHECK (status IN ('REGISTERED', 'ATTESTED', 'MISMATCH')),
    CONSTRAINT ck_duno_backup_artifact_attestation CHECK (
        (status = 'REGISTERED' AND attested_by IS NULL AND attested_at IS NULL
            AND observed_sha256 IS NULL AND observed_size_bytes IS NULL)
        OR
        (status IN ('ATTESTED', 'MISMATCH') AND attested_by IS NOT NULL AND attested_at IS NOT NULL
            AND observed_sha256 IS NOT NULL AND observed_size_bytes > 0)
    )
);

CREATE INDEX idx_duno_backup_artifact_created
    ON duno_backup_artifact (created_at DESC, id DESC);
CREATE INDEX idx_duno_backup_artifact_status
    ON duno_backup_artifact (status, id DESC);

CREATE FUNCTION duno_guard_backup_artifact_mutation() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'backup artifact records are append-only' USING ERRCODE = '23514';
    END IF;
    IF OLD.status <> 'REGISTERED' THEN
        RAISE EXCEPTION 'backup artifact attestation is immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.id <> OLD.id OR NEW.storage_reference <> OLD.storage_reference
        OR NEW.sha256 <> OLD.sha256 OR NEW.size_bytes <> OLD.size_bytes
        OR NEW.backup_kind <> OLD.backup_kind OR NEW.created_by <> OLD.created_by
        OR NEW.created_at <> OLD.created_at THEN
        RAISE EXCEPTION 'backup artifact manifest is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_artifact_immutable
    BEFORE UPDATE OR DELETE ON duno_backup_artifact
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_artifact_mutation();
