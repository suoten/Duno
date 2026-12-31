-- Add opt-in sensitive-field metadata and distinct per-field read/write permissions.
-- Existing fields remain non-sensitive, preserving their current access behavior.
ALTER TABLE duno_data_model_field
    ADD COLUMN sensitive BOOLEAN NOT NULL DEFAULT FALSE;

CREATE FUNCTION duno_register_data_model_field_permissions() RETURNS trigger AS $$
DECLARE
    parent_model_code VARCHAR(64);
    field_resource VARCHAR(64);
BEGIN
    SELECT model_code INTO parent_model_code
      FROM duno_data_model
     WHERE id = NEW.model_id;

    IF parent_model_code IS NULL
       OR parent_model_code !~ '^[a-z][a-z0-9_]{1,62}$'
       OR NEW.field_code !~ '^[a-z][a-z0-9_]{0,62}$' THEN
        RAISE EXCEPTION 'invalid model or field code for field permission registration'
            USING ERRCODE = '23514';
    END IF;

    -- Compact deterministic resource identity, independent of truncation collisions.
    field_resource := 'duno_f_' || left(NEW.field_code, 16) || '_'
        || left(md5(parent_model_code || ':' || NEW.field_code), 16);

    INSERT INTO duno_permission
        (permission_code, permission_name, resource_code, action_code, description)
    VALUES
        ('data.' || parent_model_code || '.field.' || left(NEW.field_code, 24) || '_'
             || left(md5(parent_model_code || ':' || NEW.field_code), 12) || '.read',
         '读取敏感字段', field_resource, 'read',
         '模型敏感字段读取权限：' || parent_model_code || '.' || NEW.field_code),
        ('data.' || parent_model_code || '.field.' || left(NEW.field_code, 24) || '_'
             || left(md5(parent_model_code || ':' || NEW.field_code), 12) || '.write',
         '写入敏感字段', field_resource, 'write',
         '模型敏感字段写入权限：' || parent_model_code || '.' || NEW.field_code)
    ON CONFLICT (permission_code) DO NOTHING;

    IF EXISTS (
        SELECT 1
          FROM (VALUES
              ('data.' || parent_model_code || '.field.' || left(NEW.field_code, 24) || '_'
                  || left(md5(parent_model_code || ':' || NEW.field_code), 12) || '.read', 'read'),
              ('data.' || parent_model_code || '.field.' || left(NEW.field_code, 24) || '_'
                  || left(md5(parent_model_code || ':' || NEW.field_code), 12) || '.write', 'write')
          ) AS expected(permission_code, action_code)
          JOIN duno_permission p USING (permission_code)
         WHERE p.resource_code <> field_resource
            OR p.action_code <> expected.action_code
    ) THEN
        RAISE EXCEPTION 'field permission code is already bound to another resource/action'
            USING ERRCODE = '23505';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- Register permissions for existing fields. No role receives a grant implicitly.
INSERT INTO duno_permission
    (permission_code, permission_name, resource_code, action_code, description)
SELECT 'data.' || m.model_code || '.field.' || left(f.field_code, 24) || '_'
           || left(md5(m.model_code || ':' || f.field_code), 12) || '.' || actions.action_code,
       actions.permission_name,
       'duno_f_' || left(f.field_code, 16) || '_'
           || left(md5(m.model_code || ':' || f.field_code), 16),
       actions.action_code,
       '模型敏感字段权限：' || m.model_code || '.' || f.field_code
  FROM duno_data_model_field f
  JOIN duno_data_model m ON m.id = f.model_id
 CROSS JOIN (VALUES
     ('read', '读取敏感字段'),
     ('write', '写入敏感字段')
 ) AS actions(action_code, permission_name)
ON CONFLICT (permission_code) DO NOTHING;

DO $field_permission_backfill$
BEGIN
    IF EXISTS (
        SELECT 1
          FROM duno_data_model_field f
          JOIN duno_data_model m ON m.id = f.model_id
          CROSS JOIN LATERAL (VALUES
              ('read', 'data.' || m.model_code || '.field.' || left(f.field_code, 24) || '_'
                   || left(md5(m.model_code || ':' || f.field_code), 12) || '.read'),
              ('write', 'data.' || m.model_code || '.field.' || left(f.field_code, 24) || '_'
                   || left(md5(m.model_code || ':' || f.field_code), 12) || '.write')
          ) AS expected(action_code, permission_code)
          JOIN duno_permission p USING (permission_code)
         WHERE p.resource_code <> 'duno_f_' || left(f.field_code, 16) || '_'
                   || left(md5(m.model_code || ':' || f.field_code), 16)
            OR p.action_code <> expected.action_code
    ) THEN
        RAISE EXCEPTION 'existing field permission code is bound to an unexpected resource/action';
    END IF;
END;
$field_permission_backfill$;

CREATE TRIGGER trg_duno_register_data_model_field_permissions
AFTER INSERT ON duno_data_model_field
FOR EACH ROW EXECUTE FUNCTION duno_register_data_model_field_permissions();

COMMENT ON COLUMN duno_data_model_field.sensitive IS
    'When true, reads require the field-specific read permission and writes require the field-specific write permission.';
