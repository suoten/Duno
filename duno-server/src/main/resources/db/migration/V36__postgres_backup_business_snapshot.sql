ALTER TABLE duno_backup_artifact
    ADD COLUMN business_snapshot JSONB,
    ADD CONSTRAINT ck_duno_backup_artifact_business_snapshot
        CHECK (
            business_snapshot IS NULL
            OR (
                jsonb_typeof(business_snapshot) = 'object'
                AND business_snapshot->>'formatVersion' = '1'
                AND jsonb_typeof(business_snapshot->'tableRowCounts') = 'object'
                AND business_snapshot->>'migrationVersion' IS NOT NULL
                AND business_snapshot->>'capturedAt' IS NOT NULL
            )
        );

CREATE FUNCTION duno_guard_backup_business_snapshot_mutation() RETURNS trigger AS $$
BEGIN
    IF NEW.business_snapshot IS DISTINCT FROM OLD.business_snapshot THEN
        RAISE EXCEPTION 'backup business snapshot baseline is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_business_snapshot_immutable
    BEFORE UPDATE ON duno_backup_artifact
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_business_snapshot_mutation();
