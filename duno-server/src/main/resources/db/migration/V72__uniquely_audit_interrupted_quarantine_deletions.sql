-- A deletion interruption is a single system event per immutable execution.
-- The execution-scoped unique key makes duplicate recovery audit appends impossible
-- even if a future caller bypasses the service-level PostgreSQL advisory lock.
CREATE UNIQUE INDEX uq_duno_quarantine_delete_interrupted_audit_execution
    ON duno_security_event ((detail_json ->> 'deletionExecutionId'))
    WHERE event_type = 'BACKUP_QUARANTINE_FILE_DELETE_INTERRUPTED'
      AND detail_json ? 'deletionExecutionId';
