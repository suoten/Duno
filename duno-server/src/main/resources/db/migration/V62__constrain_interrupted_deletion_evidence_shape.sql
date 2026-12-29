ALTER TABLE duno_backup_quarantine_deletion_execution
    ADD CONSTRAINT ck_duno_backup_quarantine_delete_recovery_shape
        CHECK (
            (recovery_assessment IN ('PRESENT_MATCH', 'PRESENT_MISMATCH')
                AND recovery_observed_sha256 IS NOT NULL AND recovery_observed_size_bytes IS NOT NULL)
            OR (recovery_assessment IN ('MISSING', 'UNSAFE_PATH', 'UNAVAILABLE')
                AND recovery_observed_sha256 IS NULL AND recovery_observed_size_bytes IS NULL)
            OR (recovery_assessment IS NULL AND recovery_checked_at IS NULL
                AND recovery_observed_sha256 IS NULL AND recovery_observed_size_bytes IS NULL)
        );
