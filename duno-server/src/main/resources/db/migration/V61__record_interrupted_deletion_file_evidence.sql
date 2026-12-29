ALTER TABLE duno_backup_quarantine_deletion_execution
    ADD COLUMN recovery_assessment VARCHAR(24),
    ADD COLUMN recovery_checked_at TIMESTAMPTZ,
    ADD COLUMN recovery_observed_sha256 CHAR(64),
    ADD COLUMN recovery_observed_size_bytes BIGINT;

ALTER TABLE duno_backup_quarantine_deletion_execution
    ADD CONSTRAINT ck_duno_backup_quarantine_delete_recovery_assessment
        CHECK (recovery_assessment IS NULL OR recovery_assessment IN
            ('PRESENT_MATCH', 'PRESENT_MISMATCH', 'MISSING', 'UNSAFE_PATH', 'UNAVAILABLE')),
    ADD CONSTRAINT ck_duno_backup_quarantine_delete_recovery_evidence
        CHECK (
            (recovery_assessment IS NULL AND recovery_checked_at IS NULL
                AND recovery_observed_sha256 IS NULL AND recovery_observed_size_bytes IS NULL)
            OR (recovery_assessment IS NOT NULL AND recovery_checked_at IS NOT NULL
                AND ((recovery_observed_sha256 IS NULL AND recovery_observed_size_bytes IS NULL)
                    OR (recovery_observed_sha256 IS NOT NULL AND recovery_observed_size_bytes IS NOT NULL
                        AND recovery_observed_size_bytes >= 0)))
        ),
    ADD CONSTRAINT ck_duno_backup_quarantine_delete_recovery_match
        CHECK (recovery_assessment IS DISTINCT FROM 'PRESENT_MATCH'
            OR (recovery_observed_sha256 = verified_sha256
                AND recovery_observed_size_bytes = verified_size_bytes)),
    ADD CONSTRAINT ck_duno_backup_quarantine_delete_recovery_mismatch
        CHECK (recovery_assessment IS DISTINCT FROM 'PRESENT_MISMATCH'
            OR (recovery_observed_sha256 IS NOT NULL AND recovery_observed_size_bytes IS NOT NULL
                AND (recovery_observed_sha256 <> verified_sha256
                    OR recovery_observed_size_bytes <> verified_size_bytes)));

CREATE OR REPLACE FUNCTION duno_guard_backup_quarantine_delete_recovery_evidence() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.recovery_assessment IS NOT NULL OR NEW.recovery_checked_at IS NOT NULL
           OR NEW.recovery_observed_sha256 IS NOT NULL OR NEW.recovery_observed_size_bytes IS NOT NULL THEN
            RAISE EXCEPTION 'recovery evidence can only be added during interrupted execution reconciliation'
                USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF OLD.recovery_assessment IS NOT NULL
       AND (OLD.recovery_assessment IS DISTINCT FROM NEW.recovery_assessment
            OR OLD.recovery_checked_at IS DISTINCT FROM NEW.recovery_checked_at
            OR OLD.recovery_observed_sha256 IS DISTINCT FROM NEW.recovery_observed_sha256
            OR OLD.recovery_observed_size_bytes IS DISTINCT FROM NEW.recovery_observed_size_bytes) THEN
        RAISE EXCEPTION 'interruption recovery evidence is immutable' USING ERRCODE = '23514';
    END IF;
    IF OLD.recovery_assessment IS NULL AND NEW.recovery_assessment IS NOT NULL
       AND (OLD.status <> 'PREPARING' OR NEW.status <> 'FAILED'
            OR NEW.recovery_checked_at IS NULL) THEN
        RAISE EXCEPTION 'recovery evidence is only valid on the PREPARING to FAILED transition'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.recovery_assessment IS NULL
       AND (NEW.recovery_checked_at IS NOT NULL OR NEW.recovery_observed_sha256 IS NOT NULL
            OR NEW.recovery_observed_size_bytes IS NOT NULL) THEN
        RAISE EXCEPTION 'recovery evidence fields must be populated together' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_duno_backup_quarantine_delete_recovery_evidence
    BEFORE INSERT OR UPDATE ON duno_backup_quarantine_deletion_execution
    FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_quarantine_delete_recovery_evidence();

CREATE INDEX idx_duno_quarantine_delete_recovery_assessment
    ON duno_backup_quarantine_deletion_execution(recovery_assessment, recovery_checked_at DESC)
    WHERE recovery_assessment IS NOT NULL;
