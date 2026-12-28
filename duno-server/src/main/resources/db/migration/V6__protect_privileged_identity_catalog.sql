-- Preserve the identity of the three privileged roles and the security
-- administration permission catalog entries. These identifiers participate in
-- separation-of-duties and grant-protection policies and must not be mutable.

CREATE OR REPLACE FUNCTION duno_guard_privileged_role_identity()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF OLD.role_code IN ('sys_admin', 'sec_admin', 'audit_admin') THEN
            RAISE EXCEPTION 'Privileged role identity cannot be deleted'
                USING ERRCODE = '23514',
                      CONSTRAINT = 'ck_duno_privileged_role_identity';
        END IF;
        RETURN OLD;
    END IF;

    IF OLD.role_code IN ('sys_admin', 'sec_admin', 'audit_admin')
       OR NEW.role_code IN ('sys_admin', 'sec_admin', 'audit_admin') THEN
        IF NEW.role_code IS DISTINCT FROM OLD.role_code
           OR NEW.privileged_sod IS DISTINCT FROM OLD.privileged_sod THEN
            RAISE EXCEPTION 'Privileged role code and SOD marker are immutable'
                USING ERRCODE = '23514',
                      CONSTRAINT = 'ck_duno_privileged_role_identity';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_duno_guard_privileged_role_identity
BEFORE UPDATE OF role_code, privileged_sod OR DELETE
ON duno_role
FOR EACH ROW
EXECUTE FUNCTION duno_guard_privileged_role_identity();

CREATE OR REPLACE FUNCTION duno_guard_security_permission_catalog()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF OLD.permission_code IN ('security.role.manage', 'security.permission.manage') THEN
        IF TG_OP = 'DELETE' THEN
            RAISE EXCEPTION 'Protected security permission cannot be deleted'
                USING ERRCODE = '23514',
                      CONSTRAINT = 'ck_duno_security_permission_catalog';
        END IF;

        IF NEW.permission_code IS DISTINCT FROM OLD.permission_code THEN
            RAISE EXCEPTION 'Protected security permission code is immutable'
                USING ERRCODE = '23514',
                      CONSTRAINT = 'ck_duno_security_permission_catalog';
        END IF;
    END IF;
    IF TG_OP = 'DELETE' THEN\n        RETURN OLD;\n    END IF;\n    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_duno_guard_security_permission_catalog
BEFORE UPDATE OF permission_code OR DELETE
ON duno_permission
FOR EACH ROW
EXECUTE FUNCTION duno_guard_security_permission_catalog();
