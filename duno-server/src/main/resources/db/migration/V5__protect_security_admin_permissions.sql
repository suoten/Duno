-- Guard the security administration permissions at the database boundary.
-- Application checks are still required; this trigger prevents accidental or
-- out-of-band grants from turning ordinary roles into security administrators.

CREATE OR REPLACE FUNCTION duno_guard_security_admin_permissions()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    target_role_code VARCHAR(64);
    target_permission_code VARCHAR(128);
BEGIN
    IF TG_OP = 'DELETE' THEN
        SELECT role_code INTO target_role_code
          FROM duno_role WHERE id = OLD.role_id;
        SELECT permission_code INTO target_permission_code
          FROM duno_permission WHERE id = OLD.permission_id;

        IF target_role_code = 'sec_admin'
           AND target_permission_code IN ('security.role.manage', 'security.permission.manage') THEN
            RAISE EXCEPTION 'Mandatory security administrator permission cannot be removed'
                USING ERRCODE = '23514',
                      CONSTRAINT = 'ck_duno_sec_admin_permission_protected';
        END IF;
        RETURN OLD;
    END IF;

    SELECT role_code INTO target_role_code
      FROM duno_role WHERE id = NEW.role_id;
    SELECT permission_code INTO target_permission_code
      FROM duno_permission WHERE id = NEW.permission_id;

    IF target_permission_code IN ('security.role.manage', 'security.permission.manage')
       AND target_role_code <> 'sec_admin' THEN
        RAISE EXCEPTION 'Security administration permissions are reserved for sec_admin'
            USING ERRCODE = '23514',
                  CONSTRAINT = 'ck_duno_security_admin_permissions_reserved';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_duno_guard_security_admin_permissions
BEFORE INSERT OR UPDATE OF role_id, permission_id OR DELETE
ON duno_role_permission
FOR EACH ROW
EXECUTE FUNCTION duno_guard_security_admin_permissions();
