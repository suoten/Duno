CREATE TABLE duno_backup_verification (
    id BIGSERIAL PRIMARY KEY,
    backup_artifact_id BIGINT NOT NULL REFERENCES duno_backup_artifact(id),
    status VARCHAR(16) NOT NULL,
    observed_sha256 CHAR(64),
    observed_size_bytes BIGINT,
    detail VARCHAR(500) NOT NULL,
    verified_by BIGINT NOT NULL REFERENCES duno_user(id),
    verified_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_duno_backup_verification_status
        CHECK (status IN ('MATCH', 'MISMATCH', 'UNAVAILABLE')),
    CONSTRAINT ck_duno_backup_verification_observation CHECK (
        (status IN ('MATCH', 'MISMATCH') AND observed_sha256 ~ '^[0-9a-f]{64}$'
            AND observed_size_bytes >= 0)
        OR
        (status = 'UNAVAILABLE' AND observed_sha256 IS NULL AND observed_size_bytes IS NULL)
    )
);

CREATE INDEX idx_duno_backup_verification_artifact
    ON duno_backup_verification (backup_artifact_id, id DESC);

CREATE FUNCTION duno_guard_backup_verification_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'platform backup verification records are append-only'
        USING ERRCODE = '23514';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_verification_immutable
    BEFORE UPDATE OR DELETE ON duno_backup_verification
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_verification_mutation();
