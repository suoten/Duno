-- A pending enrollment is short-lived and distinct from an activated MFA credential.
ALTER TABLE duno_user
    ADD COLUMN mfa_enrollment_expires_at TIMESTAMPTZ;

ALTER TABLE duno_user
    ADD CONSTRAINT ck_duno_user_mfa_enrollment_expiry
    CHECK (
        mfa_enrollment_expires_at IS NULL
        OR (mfa_enabled = FALSE AND mfa_confirmed_at IS NULL
            AND mfa_secret_ciphertext IS NOT NULL)
    );

CREATE INDEX ix_duno_user_mfa_enrollment_expiry
    ON duno_user(mfa_enrollment_expires_at)
    WHERE mfa_enrollment_expires_at IS NOT NULL;
