-- Preserve the accountable owner at the moment an alert action or SLA breach occurs.
-- Existing append-only history is intentionally left NULL: its historical owner
-- cannot be reconstructed reliably after reassignment.
ALTER TABLE duno_backup_operational_alert_action
    ADD COLUMN assignee_user_id BIGINT REFERENCES duno_user(id);

ALTER TABLE duno_backup_operational_alert_escalation
    ADD COLUMN assignee_user_id BIGINT REFERENCES duno_user(id);

CREATE INDEX idx_duno_backup_operational_alert_action_assignee_time
    ON duno_backup_operational_alert_action(assignee_user_id, created_at DESC)
    WHERE assignee_user_id IS NOT NULL;

CREATE INDEX idx_duno_backup_operational_alert_escalation_assignee_time
    ON duno_backup_operational_alert_escalation(assignee_user_id, escalated_at DESC)
    WHERE assignee_user_id IS NOT NULL;

COMMENT ON COLUMN duno_backup_operational_alert_action.assignee_user_id IS
    'Owner snapshot when this action was recorded; NULL for pre-V81 history.';
COMMENT ON COLUMN duno_backup_operational_alert_escalation.assignee_user_id IS
    'Owner snapshot when the SLA breach was recorded; NULL for pre-V81 history.';

-- Use the owner snapshot, not the alert's possibly reassigned current owner,
-- as the recipient of an escalation notification.
CREATE OR REPLACE FUNCTION duno_notify_backup_alert_sla_escalation() RETURNS trigger AS $$
DECLARE
    alert_event_type VARCHAR(64);
    alert_summary VARCHAR(500);
BEGIN
    SELECT event_type, summary
      INTO alert_event_type, alert_summary
      FROM duno_backup_operational_alert
     WHERE id = NEW.alert_id;

    IF NEW.assignee_user_id IS NOT NULL THEN
        INSERT INTO duno_user_notification
            (user_id, notification_type, title, message, related_alert_id, dedupe_key)
        VALUES (
            NEW.assignee_user_id,
            'BACKUP_ALERT_SLA_ESCALATED',
            '备份运维告警 SLA 已升级',
            '告警 ' || alert_event_type || ' 已超过'
                || CASE NEW.stage WHEN 'ACKNOWLEDGEMENT' THEN '确认' ELSE '解决' END
                || '时限，严重等级由 ' || NEW.severity_before || ' 提升至 ' || NEW.severity_after
                || '。' || alert_summary,
            NEW.alert_id,
            'backup-alert-sla-' || NEW.alert_id || '-' || NEW.stage
        )
        ON CONFLICT (dedupe_key) DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
