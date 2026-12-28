CREATE TABLE duno_backup_archive_inspection (
    id BIGSERIAL PRIMARY KEY,
    backup_artifact_id BIGINT NOT NULL REFERENCES duno_backup_artifact(id),
    status VARCHAR(20) NOT NULL,
    archive_entries BIGINT,
    detail VARCHAR(500) NOT NULL,
    inspected_by BIGINT NOT NULL REFERENCES duno_user(id),
    inspected_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_duno_backup_archive_inspection_status
        CHECK (status IN ('ARCHIVE_VALID', 'INVALID', 'UNAVAILABLE')),
    CONSTRAINT ck_duno_backup_archive_inspection_entries
        CHECK ((status = 'ARCHIVE_VALID' AND archive_entries > 0)
            OR (status <> 'ARCHIVE_VALID' AND archive_entries IS NULL))
);

CREATE INDEX idx_duno_backup_archive_inspection_history
    ON duno_backup_archive_inspection (backup_artifact_id, id DESC);

CREATE FUNCTION duno_guard_backup_archive_inspection_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'backup archive inspection records are append-only'
        USING ERRCODE = '23514';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_archive_inspection_immutable
    BEFORE UPDATE OR DELETE ON duno_backup_archive_inspection
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_archive_inspection_mutation();
