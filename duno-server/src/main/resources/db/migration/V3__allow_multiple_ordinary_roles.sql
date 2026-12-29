-- Replace the temporary one-role-per-user guard with the intended rule:
-- users may hold multiple ordinary roles, but at most one privileged SOD role.
DROP INDEX IF EXISTS uq_duno_user_single_role;

CREATE INDEX ix_duno_user_role_user_id ON duno_user_role(user_id);

CREATE OR REPLACE FUNCTION duno_enforce_single_privileged_role()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    new_is_privileged BOOLEAN;
    existing_privileged_count INTEGER;
BEGIN
    -- Serialize all role assignments for this user, including assignments
    -- performed outside the application service.
    PERFORM 1 FROM duno_user WHERE id = NEW.user_id FOR UPDATE;

    SELECT privileged_sod
      INTO new_is_privileged
      FROM duno_role
     WHERE id = NEW.role_id;

    IF COALESCE(new_is_privileged, FALSE) THEN
        SELECT COUNT(*)
          INTO existing_privileged_count
          FROM duno_user_role ur
          JOIN duno_role r ON r.id = ur.role_id
         WHERE ur.user_id = NEW.user_id
           AND r.privileged_sod = TRUE
           AND (TG_OP <> 'UPDATE' OR ur.id <> NEW.id);

        IF existing_privileged_count > 0 THEN
            RAISE EXCEPTION 'A user may hold only one privileged SOD role'
                USING ERRCODE = '23505',
                      CONSTRAINT = 'uq_duno_user_single_privileged_role';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_duno_single_privileged_role
BEFORE INSERT OR UPDATE OF user_id, role_id ON duno_user_role
FOR EACH ROW
EXECUTE FUNCTION duno_enforce_single_privileged_role();
