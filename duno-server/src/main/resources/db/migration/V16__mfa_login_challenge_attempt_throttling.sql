-- Persist MFA login-challenge failures across requests and application instances.
-- The table is intentionally separate from enrollment throttling: successful enrollment
-- must never clear a login challenge lockout, and vice versa.
CREATE TABLE duno_mfa_login_attempt (
    user_id BIGINT PRIMARY KEY REFERENCES duno_user(id) ON DELETE CASCADE,
    window_started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    failed_attempts INTEGER NOT NULL DEFAULT 0,
    locked_until TIMESTAMPTZ,
    CONSTRAINT ck_duno_mfa_login_attempt_count
        CHECK (failed_attempts BETWEEN 0 AND 5)
);
