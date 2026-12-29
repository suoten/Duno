ALTER TABLE duno_backup_quarantine
    ADD COLUMN integrity_status VARCHAR(16) NOT NULL DEFAULT 'NOT_CHECKED',
    ADD COLUMN last_integrity_check_at TIMESTAMPTZ,
    ADD COLUMN integrity_error VARCHAR(1000);

ALTER TABLE duno_backup_quarantine
    ADD CONSTRAINT ck_duno_backup_quarantine_integrity_status
        CHECK (integrity_status IN ('NOT_CHECKED', 'MATCH', 'MISMATCH', 'UNAVAILABLE')),
    ADD CONSTRAINT ck_duno_backup_quarantine_integrity_evidence
        CHECK (
            (integrity_status = 'NOT_CHECKED' AND last_integrity_check_at IS NULL AND integrity_error IS NULL)
            OR (integrity_status = 'MATCH' AND last_integrity_check_at IS NOT NULL AND integrity_error IS NULL)
            OR (integrity_status IN ('MISMATCH', 'UNAVAILABLE')
                AND last_integrity_check_at IS NOT NULL AND integrity_error IS NOT NULL)
        );

CREATE INDEX idx_duno_backup_quarantine_integrity_due
    ON duno_backup_quarantine (last_integrity_check_at, id)
    WHERE status = 'QUARANTINED';
