-- Bind each migration task to the exact immutable release contract it was reviewed against.
-- A task created before the first metadata release (from_release = 0) has no release binding.
ALTER TABLE duno_data_model_release
    ADD CONSTRAINT uq_duno_model_release_contract_identity
    UNIQUE (model_id, release_number, sql_sha256, table_name);

ALTER TABLE duno_data_model_migration_task
    ADD COLUMN install_release_number INTEGER,
    ADD COLUMN install_release_sha256 CHAR(64),
    ADD COLUMN install_table_name VARCHAR(63),
    ADD CONSTRAINT ck_duno_model_migration_task_release_binding CHECK (
        (install_release_number IS NULL AND install_release_sha256 IS NULL AND install_table_name IS NULL)
        OR
        (install_release_number IS NOT NULL AND install_release_number > 0
         AND install_release_sha256 IS NOT NULL AND install_release_sha256 ~ '^[0-9a-f]{64}$'
         AND install_table_name IS NOT NULL AND install_table_name ~ '^duno_biz_[a-z][a-z0-9_]*_[0-9a-f]{8}$')
    ),
    ADD CONSTRAINT fk_duno_model_migration_task_release_contract
        FOREIGN KEY (model_id, install_release_number, install_release_sha256, install_table_name)
        REFERENCES duno_data_model_release (model_id, release_number, sql_sha256, table_name)
        ON DELETE RESTRICT;

-- Backfill existing tasks when the exact source release is still available.
UPDATE duno_data_model_migration_task t
   SET install_release_number = r.release_number,
       install_release_sha256 = r.sql_sha256,
       install_table_name = r.table_name
  FROM duno_data_model_migration_record mr
  JOIN duno_data_model_release r
    ON r.model_id = mr.model_id AND r.release_number = mr.from_release
 WHERE t.migration_record_id = mr.id
   AND mr.from_release > 0;

CREATE FUNCTION duno_validate_model_migration_task_release_contract() RETURNS trigger AS $$
DECLARE
    record_release INTEGER;
    record_model BIGINT;
    record_table VARCHAR(63);
    release_snapshot JSONB;
BEGIN
    SELECT from_release, model_id, table_name
      INTO record_release, record_model, record_table
      FROM duno_data_model_migration_record
     WHERE id = NEW.migration_record_id;

    IF NOT FOUND OR record_model IS DISTINCT FROM NEW.model_id THEN
        RAISE EXCEPTION 'migration task release binding has no matching migration record'
            USING ERRCODE = '23514';
    END IF;

    IF record_release = 0 THEN
        IF NEW.install_release_number IS NOT NULL
           OR NEW.install_release_sha256 IS NOT NULL
           OR NEW.install_table_name IS NOT NULL THEN
            RAISE EXCEPTION 'unreleased migration task cannot carry a release contract'
                USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    SELECT snapshot
      INTO release_snapshot
      FROM duno_data_model_release
     WHERE model_id = NEW.model_id
       AND release_number = record_release
       AND release_number = NEW.install_release_number
       AND sql_sha256 = NEW.install_release_sha256
       AND table_name = NEW.install_table_name;

    IF NOT FOUND
       OR record_table IS DISTINCT FROM NEW.install_table_name
       OR release_snapshot->>'tableName' IS DISTINCT FROM NEW.install_table_name
       OR COALESCE(release_snapshot->>'sql', '') = '' THEN
        RAISE EXCEPTION 'migration task must bind the exact immutable source release contract'
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_model_migration_task_release_contract
    BEFORE INSERT ON duno_data_model_migration_task
    FOR EACH ROW EXECUTE FUNCTION duno_validate_model_migration_task_release_contract();

CREATE FUNCTION duno_guard_model_migration_task_release_contract_update() RETURNS trigger AS $$
BEGIN
    IF NEW.install_release_number IS DISTINCT FROM OLD.install_release_number
       OR NEW.install_release_sha256 IS DISTINCT FROM OLD.install_release_sha256
       OR NEW.install_table_name IS DISTINCT FROM OLD.install_table_name THEN
        RAISE EXCEPTION 'migration task release contract binding is immutable'
            USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_model_migration_task_release_contract_immutable
    BEFORE UPDATE ON duno_data_model_migration_task
    FOR EACH ROW EXECUTE FUNCTION duno_guard_model_migration_task_release_contract_update();
