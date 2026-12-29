-- Enforce migration-plan separation of duties and digest binding in PostgreSQL itself.
CREATE FUNCTION duno_validate_model_migration_approval() RETURNS trigger AS $$
DECLARE
    plan_author BIGINT;
    recorded_digest CHAR(64);
BEGIN
    SELECT recorded_by, plan_sha256
      INTO plan_author, recorded_digest
      FROM duno_data_model_migration_record
     WHERE id = NEW.migration_record_id
     FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'migration plan record does not exist' USING ERRCODE = '23503';
    END IF;

    IF NEW.decided_by = plan_author THEN
        RAISE EXCEPTION 'migration plan author cannot approve their own plan'
            USING ERRCODE = '23514';
    END IF;

    IF NEW.plan_sha256 IS DISTINCT FROM recorded_digest THEN
        RAISE EXCEPTION 'migration approval digest does not match the immutable plan'
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_model_migration_approval_validate
    BEFORE INSERT ON duno_data_model_migration_approval
    FOR EACH ROW EXECUTE FUNCTION duno_validate_model_migration_approval();
