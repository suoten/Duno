-- Keep soft-delete lifecycle metadata outside generated business tables.
-- This avoids mutating user tables while DDL execution remains disabled.
CREATE TABLE duno_data_model_record_state (
    model_id BIGINT NOT NULL REFERENCES duno_data_model(id) ON DELETE RESTRICT,
    record_id BIGINT NOT NULL CHECK (record_id > 0),
    state VARCHAR(16) NOT NULL CHECK (state IN ('DELETED', 'RESTORED')),
    deleted_at TIMESTAMPTZ NOT NULL,
    deleted_by BIGINT NOT NULL REFERENCES duno_user(id) ON DELETE RESTRICT,
    restored_at TIMESTAMPTZ,
    restored_by BIGINT REFERENCES duno_user(id) ON DELETE RESTRICT,
    state_version BIGINT NOT NULL DEFAULT 1 CHECK (state_version > 0),
    PRIMARY KEY (model_id, record_id),
    CONSTRAINT ck_duno_model_record_state_restore
        CHECK (
            (state = 'DELETED' AND restored_at IS NULL AND restored_by IS NULL)
            OR
            (state = 'RESTORED' AND restored_at IS NOT NULL AND restored_by IS NOT NULL)
        )
);

CREATE INDEX idx_duno_model_record_state_deleted
    ON duno_data_model_record_state (model_id, record_id)
    WHERE state = 'DELETED';

COMMENT ON TABLE duno_data_model_record_state IS
    'Soft-delete overlay for generated model records; deleted rows remain in physical tables and can be restored.';

-- Deletion is a distinct permission. No role receives this grant automatically.
INSERT INTO duno_permission
    (permission_code, permission_name, resource_code, action_code, description)
SELECT 'data.' || m.model_code || '.delete',
       '删除/恢复业务数据',
       'duno_model_' || left(m.model_code, 40) || '_' || left(md5(m.model_code), 12),
       'delete',
       '模型软删除与恢复权限：' || m.model_code
  FROM duno_data_model m
ON CONFLICT (permission_code) DO NOTHING;

DO $model_delete_permission_backfill$
BEGIN
    IF EXISTS (
        SELECT 1
          FROM duno_data_model m
          JOIN duno_permission p
            ON p.permission_code = 'data.' || m.model_code || '.delete'
         WHERE p.resource_code <> 'duno_model_' || left(m.model_code, 40) || '_' || left(md5(m.model_code), 12)
            OR p.action_code <> 'delete'
    ) THEN
        RAISE EXCEPTION 'model delete permission code is bound to an unexpected resource/action';
    END IF;
END;
$model_delete_permission_backfill$;

CREATE FUNCTION duno_register_data_model_delete_permission() RETURNS trigger AS $$
DECLARE
    model_resource VARCHAR(64);
BEGIN
    IF NEW.model_code !~ '^[a-z][a-z0-9_]{1,62}$' THEN
        RAISE EXCEPTION 'invalid data model code for delete permission registration'
            USING ERRCODE = '23514';
    END IF;

    model_resource := 'duno_model_' || left(NEW.model_code, 40) || '_' || left(md5(NEW.model_code), 12);

    INSERT INTO duno_permission
        (permission_code, permission_name, resource_code, action_code, description)
    VALUES
        ('data.' || NEW.model_code || '.delete', '删除/恢复业务数据',
         model_resource, 'delete', '模型软删除与恢复权限：' || NEW.model_code)
    ON CONFLICT (permission_code) DO NOTHING;

    IF EXISTS (
        SELECT 1 FROM duno_permission p
         WHERE p.permission_code = 'data.' || NEW.model_code || '.delete'
           AND (p.resource_code <> model_resource OR p.action_code <> 'delete')
    ) THEN
        RAISE EXCEPTION 'model delete permission code is already bound to another resource/action'
            USING ERRCODE = '23505';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_register_data_model_delete_permission
AFTER INSERT ON duno_data_model
FOR EACH ROW EXECUTE FUNCTION duno_register_data_model_delete_permission();
