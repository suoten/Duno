-- Align the enrollment-expiry invariant with the dedicated pending-secret column.
-- Migrate any still-pending seeds created by the previous application revision.
UPDATE duno_user
   SET mfa_pending_secret_ciphertext = mfa_secret_ciphertext,
       mfa_secret_ciphertext = NULL
 WHERE mfa_enrollment_expires_at IS NOT NULL
   AND mfa_enabled = FALSE
   AND mfa_confirmed_at IS NULL
   AND mfa_pending_secret_ciphertext IS NULL
   AND mfa_secret_ciphertext IS NOT NULL;

ALTER TABLE duno_user
    DROP CONSTRAINT ck_duno_user_mfa_enrollment_expiry,
    ADD CONSTRAINT ck_duno_user_mfa_enrollment_expiry
    CHECK (
        mfa_enrollment_expires_at IS NULL
        OR (mfa_enabled = FALSE AND mfa_confirmed_at IS NULL
            AND mfa_pending_secret_ciphertext IS NOT NULL)
    );
