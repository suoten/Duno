package io.duno.server.security;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.util.List;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Pending MFA enrollment with a short expiry; confirmation does not activate MFA. */
@Service
public class MfaEnrollmentService {
    private static final long ENROLLMENT_MINUTES = 10;
    private final JdbcTemplate jdbc;
    private final TotpService totp;
    private final MfaSecretEncryptionService encryption;
    private final MfaEnrollmentAttemptService attempts;
    private final MfaRecoveryCodeService recoveryCodes;
    private final Clock clock;

    @Autowired
    public MfaEnrollmentService(JdbcTemplate jdbc, TotpService totp, MfaSecretEncryptionService encryption,
                                MfaEnrollmentAttemptService attempts, MfaRecoveryCodeService recoveryCodes) {
        this(jdbc, totp, encryption, attempts, recoveryCodes, Clock.systemUTC());
    }

    MfaEnrollmentService(JdbcTemplate jdbc, TotpService totp, MfaSecretEncryptionService encryption,
                         MfaEnrollmentAttemptService attempts, MfaRecoveryCodeService recoveryCodes, Clock clock) {
        this.jdbc = jdbc;
        this.totp = totp;
        this.encryption = encryption;
        this.attempts = attempts;
        this.recoveryCodes = recoveryCodes;
        this.clock = clock;
    }

    @Transactional
    public Enrollment begin(String username) {
        Account account = loadActiveAccount(username, true);
        if (account.mfaEnabled()) {
            throw new IllegalStateException("MFA is already active for this account");
        }
        boolean restartingConfirmedEnrollment = account.confirmedAt() != null;
        String secret = totp.generateSecret();
        String ciphertext = encryption.encrypt(secret);
        Instant expiresAt = Instant.now(clock).plus(ENROLLMENT_MINUTES, ChronoUnit.MINUTES);
        int changed = jdbc.update("""
                UPDATE duno_user
                   SET mfa_secret_ciphertext = NULL,
                       mfa_confirmed_at = NULL,
                       mfa_last_used_step = NULL,
                       mfa_pending_secret_ciphertext = ?,
                       mfa_enrollment_expires_at = ?,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND status = 'ACTIVE' AND mfa_enabled = FALSE
                """, ciphertext, Timestamp.from(expiresAt), account.id());
        if (changed != 1) throw new IllegalStateException("Unable to start MFA enrollment");
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('MFA_ENROLLMENT_STARTED', ?, ?, jsonb_build_object('expiresAt', ?, 'restarted', ?))
                """, account.id(), account.id(), Timestamp.from(expiresAt), restartingConfirmedEnrollment);
        return new Enrollment(secret, totp.provisioningUri("Duno", username, secret), expiresAt);
    }

    @Transactional
    public void confirm(String username, String code) {
        Account account = loadActiveAccount(username, false);
        Instant now = Instant.now(clock);
        if (account.mfaEnabled() || account.confirmedAt() != null
                || account.pendingSecretCiphertext() == null || account.pendingSecretCiphertext().isBlank()
                || account.enrollmentExpiresAt() == null || !account.enrollmentExpiresAt().isAfter(now)) {
            throw new IllegalStateException("No valid pending MFA enrollment is available; start again");
        }
        attempts.reserveAttempt(account.id());
        String secret = encryption.decrypt(account.pendingSecretCiphertext());
        var matching = totp.matchingStep(secret, code, now);
        if (matching.isEmpty()) {
            attempts.recordFailure(account.id());
            throw new IllegalArgumentException("Invalid MFA verification code");
        }

        long acceptedStep = matching.getAsLong();
        int changed = jdbc.update("""
                UPDATE duno_user
                   SET mfa_secret_ciphertext = mfa_pending_secret_ciphertext,
                       mfa_pending_secret_ciphertext = NULL,
                       mfa_confirmed_at = CURRENT_TIMESTAMP,
                       mfa_last_used_step = ?, mfa_enrollment_expires_at = NULL,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND status = 'ACTIVE' AND mfa_enabled = FALSE
                   AND mfa_confirmed_at IS NULL
                   AND mfa_pending_secret_ciphertext = ?
                   AND mfa_enrollment_expires_at > CURRENT_TIMESTAMP
                """, acceptedStep, account.id(), account.pendingSecretCiphertext());
        if (changed != 1) throw new IllegalArgumentException("MFA enrollment has changed or expired; start again");
        attempts.recordSuccess(account.id());
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('MFA_ENROLLMENT_CONFIRMED', ?, ?, '{}'::jsonb)
                """, account.id(), account.id());
    }

    public MfaStatus status(String username) {
        Account account = loadActiveAccount(username, false);
        Instant now = Instant.now(clock);
        boolean pending = account.pendingSecretCiphertext() != null
                && !account.pendingSecretCiphertext().isBlank()
                && account.enrollmentExpiresAt() != null
                && account.enrollmentExpiresAt().isAfter(now);
        return new MfaStatus(account.mfaEnabled(), account.confirmedAt() != null,
                pending, pending ? account.enrollmentExpiresAt() : null);
    }

    /**
     * Activates a previously confirmed factor only after a fresh TOTP proof.
     * The activation step is consumed immediately, then one-time recovery codes are issued.
     */
    @Transactional
    public List<String> activate(String username, String code) {
        Account account = loadActiveAccount(username, true);
        if (account.mfaEnabled() || account.confirmedAt() == null
                || account.secretCiphertext() == null || account.secretCiphertext().isBlank()) {
            throw new IllegalStateException("A confirmed, inactive MFA enrollment is required");
        }

        attempts.reserveAttempt(account.id());
        String secret = encryption.decrypt(account.secretCiphertext());
        var matching = totp.matchingStep(secret, code, Instant.now(clock));
        if (matching.isEmpty()) {
            attempts.recordFailure(account.id());
            throw new IllegalArgumentException("Invalid MFA activation code");
        }

        long acceptedStep = matching.getAsLong();
        int changed = jdbc.update("""
                UPDATE duno_user
                   SET mfa_enabled = TRUE, mfa_last_used_step = ?, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND status = 'ACTIVE' AND mfa_enabled = FALSE
                   AND mfa_confirmed_at IS NOT NULL
                   AND mfa_secret_ciphertext = ?
                   AND (mfa_last_used_step IS NULL OR mfa_last_used_step < ?)
                """, acceptedStep, account.id(), account.secretCiphertext(), acceptedStep);
        if (changed != 1) {
            attempts.recordFailure(account.id());
            throw new IllegalArgumentException("MFA activation could not be completed; verify the code and try again");
        }

        List<String> issuedRecoveryCodes = recoveryCodes.rotate(account.id());
        attempts.recordSuccess(account.id());
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('MFA_ENABLED', ?, ?, '{}'::jsonb)
                """, account.id(), account.id());
        return issuedRecoveryCodes;
    }

    private Account loadActiveAccount(String username, boolean lock) {
        if (username == null || username.isBlank()) throw new IllegalArgumentException("Authenticated account is required");
        try {
            Account account = jdbc.queryForObject("""
                    SELECT id, status, mfa_enabled, mfa_confirmed_at, mfa_secret_ciphertext,
                           mfa_pending_secret_ciphertext, mfa_enrollment_expires_at
                      FROM duno_user WHERE username = ?
                    """ + (lock ? " FOR UPDATE" : ""), (rs, rowNum) -> new Account(
                    rs.getLong("id"), rs.getString("status"), rs.getBoolean("mfa_enabled"),
                    rs.getTimestamp("mfa_confirmed_at") == null ? null : rs.getTimestamp("mfa_confirmed_at").toInstant(),
                    rs.getString("mfa_secret_ciphertext"), rs.getString("mfa_pending_secret_ciphertext"),
                    rs.getTimestamp("mfa_enrollment_expires_at") == null ? null
                            : rs.getTimestamp("mfa_enrollment_expires_at").toInstant()), username);
            if (account == null || !"ACTIVE".equals(account.status())) {
                throw new IllegalStateException("Only active accounts can enroll MFA");
            }
            return account;
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("Authenticated account is unavailable");
        }
    }

    public record Enrollment(String secret, String provisioningUri, Instant expiresAt) { }
    public record MfaStatus(boolean enabled, boolean confirmed, boolean pending, Instant pendingExpiresAt) { }
    record Account(long id, String status, boolean mfaEnabled, Instant confirmedAt,
                   String secretCiphertext, String pendingSecretCiphertext, Instant enrollmentExpiresAt) { }
}
