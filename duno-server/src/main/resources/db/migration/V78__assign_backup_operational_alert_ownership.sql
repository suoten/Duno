-- Add accountable ownership to active operational alerts.
ALTER TABLE duno_backup_operational_alert
    ADD COLUMN assignee_user_id BIGINT REFERENCES duno_user(id),
    ADD COLUMN assigned_at TIMESTAMPTZ,
    ADD COLUMN assignment_note VARCHAR(500),
    ADD CONSTRAINT ck_duno_backup_operational_alert_assignment
        CHECK (
            (assignee_user_id IS NULL AND assigned_at IS NULL AND assignment_note IS NULL)
            OR (assignee_user_id IS NOT NULL AND assigned_at IS NOT NULL
                AND assignment_note IS NOT NULL AND length(btrim(assignment_note)) > 0)
        );

ALTER TABLE duno_backup_operational_alert_action
    ADD COLUMN target_user_id BIGINT REFERENCES duno_user(id);

ALTER TABLE duno_backup_operational_alert_action
    DROP CONSTRAINT duno_backup_operational_alert_action_action_check;

ALTER TABLE duno_backup_operational_alert_action
    ADD CONSTRAINT ck_duno_backup_operational_alert_action_type
        CHECK (action IN ('ACKNOWLEDGED', 'RESOLVED', 'ASSIGNED', 'REASSIGNED'));

CREATE INDEX idx_duno_backup_operational_alert_assignee_active
    ON duno_backup_operational_alert(assignee_user_id, last_seen_at DESC)
    WHERE status IN ('OPEN', 'ACKNOWLEDGED');

ALTER TABLE duno_backup_operational_alert_action
    ADD CONSTRAINT ck_duno_backup_operational_alert_action_assignment_target
        CHECK (
            (action IN ('ASSIGNED', 'REASSIGNED') AND target_user_id IS NOT NULL)
            OR (action IN ('ACKNOWLEDGED', 'RESOLVED') AND target_user_id IS NULL)
        );
