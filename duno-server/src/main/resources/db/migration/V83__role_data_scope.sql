-- Role-level row data scopes. Multiple assigned roles are combined as a union.
-- Existing privileged roles retain global visibility; ordinary roles default to self-only.
CREATE TABLE duno_role_data_scope (
    role_id BIGINT PRIMARY KEY REFERENCES duno_role(id) ON DELETE CASCADE,
    scope_type VARCHAR(32) NOT NULL DEFAULT 'SELF',
    updated_by BIGINT REFERENCES duno_user(id),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_duno_role_data_scope_type
        CHECK (scope_type IN ('ALL', 'DEPARTMENT', 'DEPARTMENT_TREE', 'SELF'))
);

INSERT INTO duno_role_data_scope (role_id, scope_type)
SELECT id, CASE WHEN privileged_sod THEN 'ALL' ELSE 'SELF' END
  FROM duno_role;

CREATE INDEX ix_duno_role_data_scope_type
    ON duno_role_data_scope(scope_type, role_id);

-- A privileged separation-of-duties role must retain its global identity scope.
CREATE OR REPLACE FUNCTION duno_guard_privileged_role_data_scope()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    old_role_is_privileged BOOLEAN := FALSE;
    new_role_is_privileged BOOLEAN := FALSE;
BEGIN
    IF TG_OP IN ('UPDATE', 'DELETE') THEN
        SELECT privileged_sod INTO old_role_is_privileged
          FROM duno_role WHERE id = OLD.role_id;
        IF COALESCE(old_role_is_privileged, FALSE)
           AND (TG_OP = 'DELETE' OR NEW.role_id IS DISTINCT FROM OLD.role_id
                OR NEW.scope_type IS DISTINCT FROM 'ALL') THEN
            RAISE EXCEPTION 'Privileged SOD role data scope must remain ALL'
                USING ERRCODE = '23514',
                      CONSTRAINT = 'ck_duno_privileged_role_data_scope';
        END IF;
    END IF;
    IF TG_OP IN ('INSERT', 'UPDATE') THEN
        SELECT privileged_sod INTO new_role_is_privileged
          FROM duno_role WHERE id = NEW.role_id;
        IF COALESCE(new_role_is_privileged, FALSE)
           AND NEW.scope_type IS DISTINCT FROM 'ALL' THEN
            RAISE EXCEPTION 'Privileged SOD role data scope must remain ALL'
                USING ERRCODE = '23514',
                      CONSTRAINT = 'ck_duno_privileged_role_data_scope';
        END IF;
    END IF;
    IF TG_OP = 'DELETE' THEN
        RETURN OLD;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_duno_guard_privileged_role_data_scope
BEFORE INSERT OR UPDATE OR DELETE ON duno_role_data_scope
FOR EACH ROW EXECUTE FUNCTION duno_guard_privileged_role_data_scope();

COMMENT ON TABLE duno_role_data_scope IS
    'Row visibility policy per role. Policies from multiple active roles are unioned; missing policy fails closed to self-only.';
