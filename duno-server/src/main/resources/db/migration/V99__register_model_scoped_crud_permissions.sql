-- Register model-scoped CRUD permissions as part of model creation.
-- Grants are deliberately NOT assigned here; administrators must grant them to
-- ordinary roles through the existing audited role-permission workflow.
CREATE FUNCTION duno_register_data_model_permissions() RETURNS trigger AS $$
DECLARE
    model_resource VARCHAR(64);
BEGIN
    IF NEW.model_code !~ '^[a-z][a-z0-9_]{1,62}$' THEN
        RAISE EXCEPTION 'invalid data model code for permission registration'
            USING ERRCODE = '23514';
    END IF;

    -- Keep resource_code within VARCHAR(64), even for the longest valid model code.
    -- A deterministic digest suffix avoids collisions caused by truncation.
    model_resource := 'duno_model_' || left(NEW.model_code, 40) || '_' || left(md5(NEW.model_code), 12);

    INSERT INTO duno_permission
        (permission_code, permission_name, resource_code, action_code, description)
    VALUES
        ('data.' || NEW.model_code || '.read', '读取业务数据', model_resource, 'read',
         '模型数据权限：' || NEW.model_code),
        ('data.' || NEW.model_code || '.create', '创建业务数据', model_resource, 'create',
         '模型数据权限：' || NEW.model_code),
        ('data.' || NEW.model_code || '.update', '更新业务数据', model_resource, 'update',
         '模型数据权限：' || NEW.model_code)
    ON CONFLICT (permission_code) DO NOTHING;

    -- A permission-code collision must never silently bind a model to another
    -- resource/action pair.
    IF EXISTS (
        SELECT 1
          FROM (VALUES
              ('data.' || NEW.model_code || '.read', 'read'),
              ('data.' || NEW.model_code || '.create', 'create'),
              ('data.' || NEW.model_code || '.update', 'update')
          ) AS expected(permission_code, action_code)
          JOIN duno_permission p USING (permission_code)
         WHERE p.resource_code <> model_resource
            OR p.action_code <> expected.action_code
    ) THEN
        RAISE EXCEPTION 'model-scoped permission code is already bound to another resource/action'
            USING ERRCODE = '23505';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- Backfill the existing model catalog before installing the creation trigger.
INSERT INTO duno_permission
    (permission_code, permission_name, resource_code, action_code, description)
SELECT 'data.' || m.model_code || '.' || actions.action_code,
       actions.permission_name,
       'duno_model_' || left(m.model_code, 40) || '_' || left(md5(m.model_code), 12),
       actions.action_code,
       '模型数据权限：' || m.model_code
  FROM duno_data_model m
 CROSS JOIN (VALUES
     ('read', '读取业务数据'),
     ('create', '创建业务数据'),
     ('update', '更新业务数据')
 ) AS actions(action_code, permission_name)
ON CONFLICT (permission_code) DO NOTHING;

DO $model_permission_backfill$
BEGIN
    IF EXISTS (
        SELECT 1
          FROM duno_data_model m
          CROSS JOIN LATERAL (VALUES
              ('read', 'data.' || m.model_code || '.read'),
              ('create', 'data.' || m.model_code || '.create'),
              ('update', 'data.' || m.model_code || '.update')
          ) AS expected(action_code, permission_code)
          JOIN duno_permission p USING (permission_code)
         WHERE p.resource_code <> 'duno_model_' || left(m.model_code, 40) || '_' || left(md5(m.model_code), 12)
            OR p.action_code <> expected.action_code
    ) THEN
        RAISE EXCEPTION 'existing model permission code is bound to an unexpected resource/action';
    END IF;
END;
$model_permission_backfill$;

CREATE TRIGGER trg_duno_register_data_model_permissions
AFTER INSERT ON duno_data_model
FOR EACH ROW EXECUTE FUNCTION duno_register_data_model_permissions();

COMMENT ON FUNCTION duno_register_data_model_permissions() IS
    'Registers read/create/update permission catalog entries for each data model; does not grant them to any role.';
