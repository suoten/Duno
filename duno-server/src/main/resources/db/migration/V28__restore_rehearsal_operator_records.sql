CREATE TABLE duno_restore_rehearsal (
    id BIGSERIAL PRIMARY KEY,
    backup_artifact_id BIGINT NOT NULL REFERENCES duno_backup_artifact(id),
    environment_name VARCHAR(80) NOT NULL,
    reported_result VARCHAR(16) NOT NULL,
    evidence_reference VARCHAR(512) NOT NULL,
    notes VARCHAR(2000) NOT NULL DEFAULT '',
    recorded_by BIGINT NOT NULL REFERENCES duno_user(id),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_duno_restore_rehearsal_result
        CHECK (reported_result IN ('PASS', 'FAIL', 'INCOMPLETE'))
);

CREATE INDEX idx_duno_restore_rehearsal_artifact
    ON duno_restore_rehearsal (backup_artifact_id, id DESC);

CREATE FUNCTION duno_guard_restore_rehearsal_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'restore rehearsal records are append-only' USING ERRCODE = '23514';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_restore_rehearsal_immutable
    BEFORE UPDATE OR DELETE ON duno_restore_rehearsal
    FOR EACH ROW EXECUTE FUNCTION duno_guard_restore_rehearsal_mutation();

CREATE FUNCTION duno_require_attested_backup_for_rehearsal() RETURNS trigger AS $$
DECLARE
    artifact_status VARCHAR(16);
    witness_id BIGINT;
BEGIN
    SELECT status, attested_by INTO artifact_status, witness_id
      FROM duno_backup_artifact WHERE id = NEW.backup_artifact_id FOR SHARE;
    IF NOT FOUND OR artifact_status <> 'ATTESTED' THEN
        RAISE EXCEPTION 'restore rehearsal requires an attested backup manifest'
            USING ERRCODE = '23514';
    END IF;
    IF witness_id = NEW.recorded_by THEN
        RAISE EXCEPTION 'restore rehearsal recorder must differ from backup attester'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_restore_rehearsal_require_attested_backup
    BEFORE INSERT ON duno_restore_rehearsal
    FOR EACH ROW EXECUTE FUNCTION duno_require_attested_backup_for_rehearsal();
