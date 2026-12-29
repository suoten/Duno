ALTER TABLE duno_backup_retention_reservation
    ADD COLUMN policy_source VARCHAR(24) NOT NULL DEFAULT 'LEGACY_UNRECORDED';

ALTER TABLE duno_backup_retention_reservation
    ADD CONSTRAINT ck_duno_backup_retention_policy_source
        CHECK (policy_source IN ('LEGACY_UNRECORDED', 'RECORDED'));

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
        IF NEW.policy_source <> 'RECORDED'
           OR NEW.minimum_age_days IS NULL OR NEW.retain_latest_per_kind IS NULL THEN
            RAISE EXCEPTION 'new retention reservations must record their policy' USING ERRCODE = '23514';
        END IF;

        SELECT status, created_at, backup_kind
          INTO artifact_status, artifact_created_at, artifact_kind
          FROM duno_backup_artifact
         WHERE id = NEW.backup_artifact_id
         FOR UPDATE;
        IF NOT FOUND OR artifact_status <> 'ATTESTED' THEN
            RAISE EXCEPTION 'only attested backup artifacts can be reserved' USING ERRCODE = '23514';
        END IF;

        PERFORM pg_advisory_xact_lock(hashtextextended(artifact_kind, 730201));

        IF artifact_created_at > CURRENT_TIMESTAMP - (NEW.minimum_age_days * INTERVAL '1 day') THEN
            RAISE EXCEPTION 'backup artifact has not reached the minimum retention age' USING ERRCODE = '23514';
        END IF;
        SELECT COUNT(*) INTO newer_count
          FROM duno_backup_artifact newer
         WHERE newer.backup_kind = artifact_kind
           AND (newer.created_at, newer.id) > (artifact_created_at, NEW.backup_artifact_id);
        IF newer_count < NEW.retain_latest_per_kind THEN
            RAISE EXCEPTION 'backup artifact is within the per-kind keep window' USING ERRCODE = '23514';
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
       OR NEW.minimum_age_days IS DISTINCT FROM OLD.minimum_age_days
       OR NEW.retain_latest_per_kind IS DISTINCT FROM OLD.retain_latest_per_kind
       OR NEW.policy_source IS DISTINCT FROM OLD.policy_source
       OR NEW.released_by IS NULL OR NEW.released_at IS NULL THEN
        RAISE EXCEPTION 'retention reservation identity and policy are immutable; only RESERVED may be released'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION duno_lock_backup_retention_kind_before_artifact_insert() RETURNS trigger AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended(NEW.backup_kind, 730201));
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_artifact_retention_kind_lock
    BEFORE INSERT ON duno_backup_artifact
    FOR EACH ROW EXECUTE FUNCTION duno_lock_backup_retention_kind_before_artifact_insert();
