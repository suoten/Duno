-- A request/quarantine may have at most one live physical deletion attempt.
-- Failed attempts remain in the append-only history and require manual review before retry.
CREATE UNIQUE INDEX uq_duno_quarantine_delete_execution_preparing_request
    ON duno_backup_quarantine_deletion_execution (deletion_request_id)
    WHERE status = 'PREPARING';

CREATE UNIQUE INDEX uq_duno_quarantine_delete_execution_preparing_quarantine
    ON duno_backup_quarantine_deletion_execution (quarantine_id)
    WHERE status = 'PREPARING';
