-- Persist server-generated MFA challenge IDs so a single challenge can only be completed once,
-- even when concurrent requests are handled by different application instances.
CREATE TABLE duno_mfa_login_challenge (
    challenge_id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES duno_user(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
    CONSTRAINT ck_duno_mfa_login_challenge_expiry
        CHECK (expires_at > created_at),
    CONSTRAINT ck_duno_mfa_login_challenge_completion
        CHECK (completed_at IS NULL OR completed_at >= created_at)
);

CREATE INDEX idx_duno_mfa_login_challenge_user_expiry
    ON duno_mfa_login_challenge (user_id, expires_at);

CREATE INDEX idx_duno_mfa_login_challenge_expiry
    ON duno_mfa_login_challenge (expires_at);
