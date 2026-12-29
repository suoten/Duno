ALTER TABLE duno_backup_restore_execution
    ADD COLUMN verification_checks JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD CONSTRAINT ck_duno_backup_restore_verification_checks_array
        CHECK (jsonb_typeof(verification_checks) = 'array');

-- Existing restore records retain an explicit empty evidence array.
-- New restore executions persist structured read-only validation results.
