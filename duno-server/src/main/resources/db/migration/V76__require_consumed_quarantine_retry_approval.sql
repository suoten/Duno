-- Every subsequent deletion attempt must carry a consumed, one-time manual retry approval.
-- The constraint is deferred because the service creates the PREPARING execution first,
-- then inserts its consumption row in the same transaction.
CREATE FUNCTION duno_assert_backup_quarantine_retry_approval_consumed() RETURNS trigger AS $$
DECLARE
    latest_prior_execution_id BIGINT;
    authorized BOOLEAN;
BEGIN
    IF TG_OP <> 'INSERT' OR NEW.status <> 'PREPARING' THEN
        RETURN NULL;
    END IF;

    SELECT MAX(id)
      INTO latest_prior_execution_id
      FROM duno_backup_quarantine_deletion_execution
     WHERE quarantine_id = NEW.quarantine_id
       AND id < NEW.id;

    -- The first deletion attempt has no prior execution and needs no retry authorization.
    IF latest_prior_execution_id IS NULL THEN
        RETURN NULL;
    END IF;

    SELECT EXISTS (
        SELECT 1
          FROM duno_backup_quarantine_deletion_retry_consumption c
          JOIN duno_backup_quarantine_deletion_review r
            ON r.id = c.review_id
           AND r.deletion_execution_id = c.prior_execution_id
           AND r.quarantine_id = NEW.quarantine_id
           AND r.disposition = 'RETRY_APPROVED'
          JOIN duno_backup_quarantine_deletion_execution prior
            ON prior.id = c.prior_execution_id
           AND prior.quarantine_id = NEW.quarantine_id
           AND prior.status = 'FAILED'
           AND prior.error_code IN ('EXECUTION_INTERRUPTED', 'FILESYSTEM_DELETE_FAILED')
           AND prior.recovery_assessment = 'PRESENT_MATCH'
         WHERE c.retry_execution_id = NEW.id
           AND c.prior_execution_id = latest_prior_execution_id
           AND c.consumed_by = NEW.executed_by
    ) INTO authorized;

    IF NOT authorized THEN
        RAISE EXCEPTION 'subsequent quarantine deletion execution requires a consumed independent retry approval'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_duno_quarantine_retry_requires_consumption
    AFTER INSERT ON duno_backup_quarantine_deletion_execution
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION duno_assert_backup_quarantine_retry_approval_consumed();
