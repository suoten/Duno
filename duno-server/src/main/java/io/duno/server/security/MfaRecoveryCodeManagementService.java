package io.duno.server.security;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Step-up protected recovery-code rotation for an already MFA-authenticated account.
 * The caller supplies only the authenticated username; the account ID is loaded server-side.
 */
@Service
public class MfaRecoveryCodeManagementService {
    private final JdbcTemplate jdbc;
    private final MfaLoginChallengeService challenges;
    private final MfaRecoveryCodeService recoveryCodes;
    private final MfaEnrollmentService enrollment;

    public MfaRecoveryCodeManagementService(
            JdbcTemplate jdbc,
            MfaLoginChallengeService challenges,
            MfaRecoveryCodeService recoveryCodes,
            MfaEnrollmentService enrollment) {
        this.jdbc = jdbc;
        this.challenges = challenges;
        this.recoveryCodes = recoveryCodes;
        this.enrollment = enrollment;
    }

    @Transactional
    public List<String> rotate(String username, String factor) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("Authenticated account is required");
        }

        long userId = loadActiveMfaUserId(username);

        if (!challenges.verify(userId, factor)) {
            throw new IllegalArgumentException("Invalid MFA verification code");
        }

        // Verification consumes a fresh TOTP step or a one-time recovery code.
        // Rotation and throttle reset join this transaction, so a failed rotation
        // cannot burn the step/code without issuing the replacement set.
        List<String> issued = recoveryCodes.rotate(userId);
        challenges.recordSuccessfulFactorUse(userId);
        return issued;
    }

    /**
     * Recovery path for a user who has lost the authenticator but can prove possession
     * of a remaining recovery code (or a current TOTP). The old factor and all old
     * recovery codes are revoked before a fresh pending enrollment is created.
     */
    @Transactional
    public MfaEnrollmentService.Enrollment resetAuthenticator(String username, String factor) {
        long userId = loadActiveMfaUserId(username);
        if (!challenges.verify(userId, factor)) {
            throw new IllegalArgumentException("Invalid MFA verification code");
        }

        int disabled = jdbc.update("""
                UPDATE duno_user
                   SET mfa_enabled = FALSE,
                       mfa_secret_ciphertext = NULL,
                       mfa_confirmed_at = NULL,
                       mfa_last_used_step = NULL,
                       mfa_pending_secret_ciphertext = NULL,
                       mfa_enrollment_expires_at = NULL,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE id = ?
                   AND status = 'ACTIVE'
                   AND mfa_enabled = TRUE
                   AND mfa_confirmed_at IS NOT NULL
                """, userId);
        if (disabled != 1) {
            throw new IllegalStateException("MFA reset could not be completed");
        }

        recoveryCodes.revokeAll(userId);
        challenges.recordSuccessfulFactorUse(userId);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('MFA_AUTHENTICATOR_RESET', ?, ?, '{}'::jsonb)
                """, userId, userId);

        return enrollment.begin(username);
    }

    private long loadActiveMfaUserId(String username) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("Authenticated account is required");
        }
        try {
            Long id = jdbc.queryForObject("""
                    SELECT id
                      FROM duno_user
                     WHERE username = ?
                       AND status = 'ACTIVE'
                       AND mfa_enabled = TRUE
                       AND mfa_confirmed_at IS NOT NULL
                    """, Long.class, username);
            if (id == null || id < 1) {
                throw new IllegalStateException("MFA is not active for this account");
            }
            return id;
        } catch (EmptyResultDataAccessException unavailable) {
            throw new IllegalStateException("MFA is not active for this account");
        }
    }
}
