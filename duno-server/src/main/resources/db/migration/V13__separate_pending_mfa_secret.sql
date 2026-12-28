-- Keep unconfirmed enrollment material separate from the active MFA credential.
ALTER TABLE duno_user
    ADD COLUMN mfa_pending_secret_ciphertext TEXT,
    ADD CONSTRAINT ck_duno_user_mfa_pending_secret_state
    CHECK (
        mfa_pending_secret_ciphertext IS NULL
        OR (mfa_enabled = FALSE AND mfa_confirmed_at IS NULL
            AND mfa_enrollment_expires_at IS NOT NULL)
    );
