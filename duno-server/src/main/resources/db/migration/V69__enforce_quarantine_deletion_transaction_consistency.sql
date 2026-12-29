-- Enforce the deletion workflow as one deferred, cross-table transaction invariant.
-- A request, quarantine, reservation and its latest execution must never commit
-- in mutually contradictory states.
CREATE OR REPLACE FUNCTION duno_assert_backup_quarantine_deletion_consistency() RETURNS trigger AS $$
DECLARE
    target_quarantine_id BIGINT;
    latest_execution_id BIGINT;
    latest_execution_status VARCHAR(16);
    latest_request_id BIGINT;
    quarantine_status VARCHAR(16);
    reservation_id BIGINT;
    reservation_status VARCHAR(16);
    request_status VARCHAR(16);
    executed_execution_id BIGINT;
BEGIN
    IF TG_TABLE_NAME = 'duno_backup_quarantine_deletion_execution'
       OR TG_TABLE_NAME = 'duno_backup_quarantine_deletion_request' THEN
        target_quarantine_id := NEW.quarantine_id;
    ELSIF TG_TABLE_NAME = 'duno_backup_quarantine' THEN
        target_quarantine_id := NEW.id;
    ELSIF TG_TABLE_NAME = 'duno_backup_retention_reservation' THEN
        SELECT id INTO target_quarantine_id
          FROM duno_backup_quarantine
         WHERE retention_reservation_id = NEW.id
         ORDER BY id DESC LIMIT 1;
        IF target_quarantine_id IS NULL THEN
            RETURN NULL;
        END IF;
    ELSE
        RAISE EXCEPTION 'unsupported deletion consistency trigger table: %', TG_TABLE_NAME
            USING ERRCODE = '23514';
    END IF;

    SELECT e.id, e.status, e.deletion_request_id,
           q.status, q.retention_reservation_id, r.status,
           dr.status, dr.executed_execution_id
      INTO latest_execution_id, latest_execution_status, latest_request_id,
           quarantine_status, reservation_id, reservation_status,
           request_status, executed_execution_id
      FROM duno_backup_quarantine q
      JOIN duno_backup_retention_reservation r ON r.id = q.retention_reservation_id
      JOIN duno_backup_quarantine_deletion_request dr ON dr.id = e.deletion_request_id AND dr.quarantine_id = q.id
      JOIN LATERAL (
          SELECT x.id, x.status, x.deletion_request_id
            FROM duno_backup_quarantine_deletion_execution x
           WHERE x.quarantine_id = q.id
           ORDER BY x.id DESC LIMIT 1
      ) e ON TRUE
     WHERE q.id = target_quarantine_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'deletion workflow is missing its execution, request, quarantine or reservation'
            USING ERRCODE = '23514';
    END IF;

    IF latest_execution_status = 'PREPARING' THEN
        IF quarantine_status <> 'DELETING' OR reservation_status <> 'RESERVED'
           OR request_status <> 'APPROVED' OR executed_execution_id IS NOT NULL THEN
            RAISE EXCEPTION 'PREPARING deletion requires DELETING quarantine, RESERVED reservation and APPROVED request'
                USING ERRCODE = '23514';
        END IF;
    ELSIF latest_execution_status = 'FAILED' THEN
        IF quarantine_status <> 'DELETE_FAILED' OR reservation_status <> 'RESERVED'
           OR request_status <> 'APPROVED' OR executed_execution_id IS NOT NULL THEN
            RAISE EXCEPTION 'FAILED deletion requires DELETE_FAILED quarantine and retained reservation'
                USING ERRCODE = '23514';
        END IF;
    ELSIF latest_execution_status = 'SUCCEEDED' THEN
        IF quarantine_status <> 'DELETED' OR reservation_status <> 'RELEASED'
           OR request_status <> 'EXECUTED' OR executed_execution_id IS DISTINCT FROM latest_execution_id
           OR latest_request_id IS DISTINCT FROM (
               SELECT id FROM duno_backup_quarantine_deletion_execution WHERE id = latest_execution_id
           ) THEN
            RAISE EXCEPTION 'SUCCEEDED deletion requires DELETED quarantine, RELEASED reservation and matching EXECUTED request'
                USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'unknown deletion execution state: %', latest_execution_status
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_duno_delete_consistency_execution
    AFTER INSERT OR UPDATE ON duno_backup_quarantine_deletion_execution
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION duno_assert_backup_quarantine_deletion_consistency();

CREATE CONSTRAINT TRIGGER trg_duno_delete_consistency_quarantine
    AFTER UPDATE ON duno_backup_quarantine
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN (NEW.status IN ('DELETING', 'DELETE_FAILED', 'DELETED'))
    EXECUTE FUNCTION duno_assert_backup_quarantine_deletion_consistency();

CREATE CONSTRAINT TRIGGER trg_duno_delete_consistency_reservation
    AFTER UPDATE ON duno_backup_retention_reservation
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN (NEW.status = 'RELEASED')
    EXECUTE FUNCTION duno_assert_backup_quarantine_deletion_consistency();

CREATE CONSTRAINT TRIGGER trg_duno_delete_consistency_request
    AFTER UPDATE ON duno_backup_quarantine_deletion_request
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN (NEW.status = 'EXECUTED')
    EXECUTE FUNCTION duno_assert_backup_quarantine_deletion_consistency();
