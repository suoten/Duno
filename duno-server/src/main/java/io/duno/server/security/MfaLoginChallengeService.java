package io.duno.server.security;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.OptionalLong;

/**
 * Verifies a second factor for an already-established, restricted login challenge.
 * This service deliberately does not create or upgrade an HTTP session; the
 * authentication entry point must enforce the MFA_CHALLENGE-only authority boundary.
 */
@Service
public class MfaLoginChallengeService {
    private final JdbcTemplate jdbc;
    private final MfaLoginAttemptService attempts;
    private final MfaTotpReplayProtectionService replayProtection;
    private final MfaRecoveryCodeService recoveryCodes;
    private final MfaSecretEncryptionService encryption;
    private final TotpService totp;

    public MfaLoginChallengeService(
            JdbcTemplate jdbc,
            MfaLoginAttemptService attempts,
            MfaTotpReplayProtectionService replayProtection,
            MfaRecoveryCodeService recoveryCodes,
            MfaSecretEncryptionService encryption,
            TotpService totp) {
        this.jdbc = jdbc;
        this.attempts = attempts;
        this.replayProtection = replayProtection;
        this.recoveryCodes = recoveryCodes;
        this.encryption = encryption;
        this.totp = totp;
    }

    /**
     * Returns true only after consuming a fresh TOTP step or a one-time recovery code.
     * The caller must only invoke this with the user ID stored in a server-side,
     * short-lived MFA challenge; it must never accept a user ID from request input.
     */
    public boolean verify(long userId, String code) {
        if (userId < 1) {
            throw new IllegalArgumentException("MFA user ID must be positive");
        }

        // Reserve before doing any credential work so parallel requests cannot exceed the budget.
        attempts.reserveAttempt(userId);

        boolean accepted = false;
        if (code != null && code.matches("[0-9]{6}")) {
            String ciphertext = loadConfirmedSecret(userId);
            if (ciphertext != null) {
                String secret = encryption.decrypt(ciphertext);
                OptionalLong matchingStep = totp.matchingStep(secret, code, Instant.now());
                accepted = matchingStep.isPresent()
                        && replayProtection.consumeStep(userId, matchingStep.getAsLong());
            }
        } else if (code != null && code.matches("[A-Za-z0-9_-]{32}")) {
            // Recovery-code consumption is atomic and records its own audit event.
            accepted = recoveryCodes.consume(userId, code);
        }

        if (!accepted) {
            attempts.recordFailure(userId);
            return false;
        }

        // Factor verification is not yet a completed login: the completion service
        // must re-check account state and promote the restricted session first.
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('MFA_FACTOR_VERIFIED', ?, ?, jsonb_build_object('method', ?))
                """, userId, userId, code.matches("[0-9]{6}") ? "TOTP" : "RECOVERY_CODE");
        return true;
    }

    /** Clears the challenge throttle only after the full login transaction is eligible to commit. */
    public void recordSuccessfulLogin(long userId) {
        attempts.recordSuccess(userId);
    }

    private String loadConfirmedSecret(long userId) {
        try {
            return jdbc.queryForObject("""
                    SELECT mfa_secret_ciphertext
                      FROM duno_user
                     WHERE id = ?
                       AND status = 'ACTIVE'
                       AND mfa_enabled = TRUE
                       AND mfa_confirmed_at IS NOT NULL
                    """, String.class, userId);
        } catch (EmptyResultDataAccessException unavailable) {
            return null;
        }
    }
}
