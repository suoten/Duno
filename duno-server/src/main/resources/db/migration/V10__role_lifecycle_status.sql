-- Add an explicit lifecycle state for ordinary roles. Existing roles remain active.
ALTER TABLE duno_role
    ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE';

ALTER TABLE duno_role
    ADD CONSTRAINT ck_duno_role_status
    CHECK (status IN ('ACTIVE', 'DISABLED'));

CREATE INDEX ix_duno_role_status ON duno_role(status);

-- Privileged SOD roles are foundational security identities and cannot be disabled.
CREATE OR REPLACE FUNCTION duno_guard_privileged_role_status()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF OLD.privileged_sod = TRUE AND NEW.status IS DISTINCT FROM OLD.status THEN
        RAISE EXCEPTION 'Privileged SOD roles cannot be disabled'
            USING ERRCODE = '23514',
                  CONSTRAINT = 'ck_duno_privileged_role_status';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_duno_guard_privileged_role_status
BEFORE UPDATE OF status ON duno_role
FOR EACH ROW
EXECUTE FUNCTION duno_guard_privileged_role_status();
