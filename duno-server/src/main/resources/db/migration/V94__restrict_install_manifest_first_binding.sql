-- Tighten the one-time install-manifest binding: it may change only manifest columns.
ALTER TABLE duno_data_model_migration_task
    ADD CONSTRAINT ck_duno_model_migration_task_install_schema CHECK (
        (install_manifest_sha256 IS NULL AND install_schema_name IS NULL)
        OR
        (install_manifest_sha256 IS NOT NULL
         AND install_schema_name IS NOT NULL
         AND length(btrim(install_schema_name)) > 0)
    );

CREATE OR REPLACE FUNCTION duno_guard_model_migration_task_install_manifest() RETURNS trigger AS $$
DECLARE
    old_unbound BOOLEAN;
    new_unbound BOOLEAN;
    statement_value JSONB;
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

    IF old_unbound AND NOT new_unbound THEN
        IF OLD.status IS DISTINCT FROM 'PREPARED'
           OR OLD.execution_enabled IS DISTINCT FROM FALSE
           OR NEW.status IS DISTINCT FROM OLD.status
           OR NEW.execution_enabled IS DISTINCT FROM OLD.execution_enabled THEN
            RAISE EXCEPTION 'install manifest can only be bound to a prepared, execution-disabled task'
                USING ERRCODE = '55000';
        END IF;

        IF NEW.install_manifest_sha256 IS NULL
           OR NEW.install_manifest_sha256 !~ '^[0-9a-f]{64}$'
           OR NEW.install_database_name IS NULL
           OR length(btrim(NEW.install_database_name)) = 0
           OR NEW.install_schema_name IS NULL
           OR length(btrim(NEW.install_schema_name)) = 0
           OR NEW.install_manifest_snapshot IS NULL
           OR jsonb_typeof(NEW.install_manifest_snapshot) IS DISTINCT FROM 'object'
           OR NEW.install_manifest_snapshot->>'formatVersion' IS DISTINCT FROM '1'
           OR jsonb_typeof(NEW.install_manifest_snapshot->'statements') IS DISTINCT FROM 'array'
           OR jsonb_array_length(NEW.install_manifest_snapshot->'statements') = 0
           OR NEW.install_manifest_bound_at IS NULL THEN
            RAISE EXCEPTION 'install manifest binding is incomplete or malformed'
                USING ERRCODE = '23514';
        END IF;

        FOR statement_value IN
            SELECT value FROM jsonb_array_elements(NEW.install_manifest_snapshot->'statements')
        LOOP
            IF jsonb_typeof(statement_value) IS DISTINCT FROM 'string'
               OR length(btrim(statement_value #>> '{}')) = 0 THEN
                RAISE EXCEPTION 'install manifest statements must be non-empty strings'
                    USING ERRCODE = '23514';
            END IF;
        END LOOP;

        -- The first binding may alter only the five manifest columns and updated_at.
        -- This prevents a privileged binding operation from becoming a general task rewrite.
        IF (to_jsonb(NEW) - ARRAY[
                'install_manifest_sha256', 'install_database_name', 'install_schema_name',
                'install_manifest_snapshot', 'install_manifest_bound_at', 'updated_at'
            ]) IS DISTINCT FROM
           (to_jsonb(OLD) - ARRAY[
                'install_manifest_sha256', 'install_database_name', 'install_schema_name',
                'install_manifest_snapshot', 'install_manifest_bound_at', 'updated_at'
            ]) THEN
            RAISE EXCEPTION 'first install manifest binding cannot modify other migration task fields'
                USING ERRCODE = '55000';
        END IF;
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
