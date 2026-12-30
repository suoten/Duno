-- Persist a compact, append-only operational record for every scheduled reconciliation.
CREATE TABLE duno_backup_quarantine_deletion_reconciliation_run (
    id BIGSERIAL PRIMARY KEY,
    outcome VARCHAR(16) NOT NULL,
    started_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    duration_ms BIGINT NOT NULL,
    stale_candidates INTEGER NOT NULL DEFAULT 0,
    recovered_executions INTEGER NOT NULL DEFAULT 0,
    skipped_executions INTEGER NOT NULL DEFAULT 0,
    failed_executions INTEGER NOT NULL DEFAULT 0,
    staged_scanned INTEGER NOT NULL DEFAULT 0,
    staged_deleted INTEGER NOT NULL DEFAULT 0,
    staged_preserved INTEGER NOT NULL DEFAULT 0,
    staged_cleanup_failures INTEGER NOT NULL DEFAULT 0,
    pending_executions BIGINT NOT NULL DEFAULT 0,
    oldest_pending_heartbeat TIMESTAMPTZ,
    staged_inventory_available BOOLEAN NOT NULL,
    staged_inventory_entries INTEGER NOT NULL DEFAULT 0,
    staged_inventory_malformed INTEGER NOT NULL DEFAULT 0,
    staged_inventory_unsafe INTEGER NOT NULL DEFAULT 0,
    staged_inventory_oldest_at TIMESTAMPTZ,
    staged_inventory_oldest_age_ms BIGINT NOT NULL DEFAULT 0,
    error_code VARCHAR(64),
    CONSTRAINT ck_duno_quarantine_reconciliation_outcome
        CHECK (outcome IN ('SUCCESS', 'DEGRADED', 'FAILED')),
    CONSTRAINT ck_duno_quarantine_reconciliation_duration CHECK (duration_ms >= 0),
    CONSTRAINT ck_duno_quarantine_reconciliation_counts CHECK (
        stale_candidates >= 0 AND recovered_executions >= 0 AND skipped_executions >= 0
        AND failed_executions >= 0 AND staged_scanned >= 0 AND staged_deleted >= 0
        AND staged_preserved >= 0 AND staged_cleanup_failures >= 0 AND pending_executions >= 0
        AND staged_inventory_entries >= 0 AND staged_inventory_malformed >= 0
        AND staged_inventory_unsafe >= 0 AND staged_inventory_oldest_age_ms >= 0
    ),
    CONSTRAINT ck_duno_quarantine_reconciliation_error CHECK (
        (outcome = 'FAILED' AND error_code IS NOT NULL)
        OR (outcome <> 'FAILED' AND error_code IS NULL)
    )
);

CREATE INDEX idx_duno_quarantine_reconciliation_history
    ON duno_backup_quarantine_deletion_reconciliation_run(id DESC);

CREATE FUNCTION duno_guard_backup_quarantine_deletion_reconciliation_run() RETURNS trigger AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'quarantine reconciliation history is append-only' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_quarantine_reconciliation_run_immutable
    BEFORE UPDATE OR DELETE ON duno_backup_quarantine_deletion_reconciliation_run
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_quarantine_deletion_reconciliation_run();
