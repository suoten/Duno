-- Persist the exact environment-bound DDL install manifest on a prepared task.
ALTER TABLE duno_data_model_migration_task
    ADD COLUMN install_manifest_sha256 CHAR(64),
    ADD COLUMN install_database_name VARCHAR(63),
    ADD COLUMN install_schema_name VARCHAR(63),
    ADD COLUMN install_manifest_snapshot JSONB,
    ADD COLUMN install_manifest_bound_at TIMESTAMPTZ,
    ADD CONSTRAINT ck_duno_model_migration_task_install_manifest CHECK (
        (install_manifest_sha256 IS NULL
         AND install_database_name IS NULL
         AND install_schema_name IS NULL
         AND install_manifest_snapshot IS NULL
         AND install_manifest_bound_at IS NULL)
        OR
        (install_manifest_sha256 IS NOT NULL
         AND install_manifest_sha256 ~ '^[0-9a-f]{64}$'
         AND install_database_name IS NOT NULL
         AND length(btrim(install_database_name)) > 0
         AND install_manifest_snapshot IS NOT NULL
         AND jsonb_typeof(install_manifest_snapshot) = 'object'
         AND install_manifest_snapshot->>'formatVersion' = '1'
         AND jsonb_typeof(install_manifest_snapshot->'statements') = 'array'
         AND jsonb_array_length(install_manifest_snapshot->'statements') > 0
         AND install_manifest_bound_at IS NOT NULL)
    );

CREATE FUNCTION duno_guard_model_migration_task_install_manifest() RETURNS trigger AS $$
DECLARE
    old_unbound BOOLEAN;
    new_unbound BOOLEAN;
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.install_manifest_sha256 IS NOT NULL
           OR NEW.install_database_name IS NOT NULL
           OR NEW.install_schema_name IS NOT NULL
           OR NEW.install_manifest_snapshot IS NOT NULL
           OR NEW.install_manifest_bound_at IS NOT NULL THEN
            RAISE EXCEPTION 'install manifest must be bound after task preparation'
                USING ERRCODE = '55000';
        END IF;
        RETURN NEW;
    END IF;

    old_unbound := OLD.install_manifest_sha256 IS NULL
        AND OLD.install_database_name IS NULL
        AND OLD.install_schema_name IS NULL
        AND OLD.install_manifest_snapshot IS NULL
        AND OLD.install_manifest_bound_at IS NULL;
    new_unbound := NEW.install_manifest_sha256 IS NULL
        AND NEW.install_database_name IS NULL
        AND NEW.install_schema_name IS NULL
        AND NEW.install_manifest_snapshot IS NULL
        AND NEW.install_manifest_bound_at IS NULL;

    IF old_unbound AND new_unbound THEN
        RETURN NEW;
    END IF;

    IF old_unbound
       AND NOT new_unbound
       AND OLD.status = 'PREPARED'
       AND OLD.execution_enabled = FALSE
       AND NEW.status = OLD.status
       AND NEW.execution_enabled = OLD.execution_enabled
       AND NEW.install_manifest_sha256 IS NOT NULL
       AND NEW.install_database_name IS NOT NULL
       AND NEW.install_manifest_snapshot IS NOT NULL
       AND NEW.install_manifest_bound_at IS NOT NULL THEN
        RETURN NEW;
    END IF;

    IF OLD.install_manifest_sha256 IS DISTINCT FROM NEW.install_manifest_sha256
       OR OLD.install_database_name IS DISTINCT FROM NEW.install_database_name
       OR OLD.install_schema_name IS DISTINCT FROM NEW.install_schema_name
       OR OLD.install_manifest_snapshot IS DISTINCT FROM NEW.install_manifest_snapshot
       OR OLD.install_manifest_bound_at IS DISTINCT FROM NEW.install_manifest_bound_at THEN
        RAISE EXCEPTION 'migration task install manifest binding is immutable'
            USING ERRCODE = '55000';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_model_migration_task_install_manifest_immutable
    BEFORE INSERT OR UPDATE ON duno_data_model_migration_task
    FOR EACH ROW EXECUTE FUNCTION duno_guard_model_migration_task_install_manifest();
