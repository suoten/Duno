-- Persist MFA enrollment confirmation failures across requests and application instances.
CREATE TABLE duno_mfa_enrollment_attempt (
    user_id BIGINT PRIMARY KEY REFERENCES duno_user(id) ON DELETE CASCADE,
    window_started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    failed_attempts INTEGER NOT NULL DEFAULT 0,
    locked_until TIMESTAMPTZ,
    CONSTRAINT ck_duno_mfa_enrollment_attempt_count
        CHECK (failed_attempts BETWEEN 0 AND 5)
);
