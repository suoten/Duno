ALTER TABLE duno_backup_restore_execution
    ADD COLUMN verification_status VARCHAR(16) NOT NULL DEFAULT 'NOT_RUN',
    ADD COLUMN verification_completed_at TIMESTAMPTZ,
    ADD COLUMN verified_table_count INTEGER,
    ADD COLUMN verified_migration_version VARCHAR(50),
    ADD COLUMN verification_detail VARCHAR(1200) NOT NULL DEFAULT '';

ALTER TABLE duno_backup_restore_execution
    ADD CONSTRAINT ck_duno_backup_restore_verification_status
        CHECK (verification_status IN ('NOT_RUN', 'PASSED', 'FAILED')),
    ADD CONSTRAINT ck_duno_backup_restore_verification_result
        CHECK (
            (verification_status = 'NOT_RUN' AND verification_completed_at IS NULL)
            OR (verification_status IN ('PASSED', 'FAILED') AND verification_completed_at IS NOT NULL)
        ),
    ADD CONSTRAINT ck_duno_backup_restore_verified_table_count
        CHECK (verified_table_count IS NULL OR verified_table_count >= 0);
