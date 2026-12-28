package io.duno.server.security;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

/**
 * Registers and confirms an MFA seed without activating MFA on the account.
 * Activation is intentionally deferred until the complete login challenge flow exists.
 */
@Service
public class MfaEnrollmentService {
    private final JdbcTemplate jdbc;
    private final TotpService totp;
    private final MfaSecretEncryptionService encryption;
    private final Clock clock;

    public MfaEnrollmentService(JdbcTemplate jdbc, TotpService totp,
                                MfaSecretEncryptionService encryption) {
        this(jdbc, totp, encryption, Clock.systemUTC());
    }

    MfaEnrollmentService(JdbcTemplate jdbc, TotpService totp,
                         MfaSecretEncryptionService encryption, Clock clock) {
        this.jdbc = jdbc;
        this.totp = totp;
        this.encryption = encryption;
        this.clock = clock;
    }

    /** Generates a new pending seed; plaintext is returned only in this response. */
    @Transactional
    public Enrollment begin(String username) {
        Account account = lockActiveAccount(username);
        if (account.mfaEnabled()) {
            throw new IllegalStateException("MFA is already active for this account");
        }
        String secret = totp.generateSecret();
        String ciphertext = encryption.encrypt(secret);
        int changed = jdbc.update("""
                UPDATE duno_user
                   SET mfa_secret_ciphertext = ?, mfa_confirmed_at = NULL,
                       mfa_last_used_step = NULL, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND status = 'ACTIVE' AND mfa_enabled = FALSE
                """, ciphertext, account.id());
        if (changed != 1) throw new IllegalStateException("Unable to start MFA enrollment");
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, subject_user_id, detail_json)
                VALUES ('MFA_ENROLLMENT_STARTED', ?, '{}'::jsonb)
                """, account.id());
        return new Enrollment(secret, totp.provisioningUri("Duno", username, secret));
    }

    /** Confirms the seed but does not activate MFA before the login challenge is deployed. */
    @Transactional
    public void confirm(String username, String code) {
        Account account = lockActiveAccount(username);
        if (account.mfaEnabled() || account.confirmedAt() != null
                || account.secretCiphertext() == null || account.secretCiphertext().isBlank()) {
            throw new IllegalStateException("No pending MFA enrollment is available");
        }
        String secret = encryption.decrypt(account.secretCiphertext());
        var matching = totp.matchingStep(secret, code, Instant.now(clock));
        if (matching.isEmpty()) throw new IllegalArgumentException("Invalid MFA verification code");

        long acceptedStep = matching.getAsLong();
        int changed = jdbc.update("""
                UPDATE duno_user
                   SET mfa_confirmed_at = CURRENT_TIMESTAMP,
                       mfa_last_used_step = ?, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND status = 'ACTIVE' AND mfa_enabled = FALSE
                   AND mfa_confirmed_at IS NULL AND mfa_secret_ciphertext = ?
                """, acceptedStep, account.id(), account.secretCiphertext());
        if (changed != 1) throw new IllegalArgumentException("MFA enrollment has changed; start again");
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, subject_user_id, detail_json)
                VALUES ('MFA_ENROLLMENT_CONFIRMED', ?, '{}'::jsonb)
                """, account.id());
    }

    private Account lockActiveAccount(String username) {
        if (username == null || username.isBlank()) throw new IllegalArgumentException("Authenticated account is required");
        try {
            Account account = jdbc.queryForObject("""
                    SELECT id, status, mfa_enabled, mfa_confirmed_at, mfa_secret_ciphertext
                      FROM duno_user WHERE username = ? FOR UPDATE
                    """, (rs, rowNum) -> new Account(
                    rs.getLong("id"), rs.getString("status"), rs.getBoolean("mfa_enabled"),
                    rs.getTimestamp("mfa_confirmed_at") == null ? null
                            : rs.getTimestamp("mfa_confirmed_at").toInstant(),
                    rs.getString("mfa_secret_ciphertext")), username);
            if (account == null || !"ACTIVE".equals(account.status())) {
                throw new IllegalStateException("Only active accounts can enroll MFA");
            }
            return account;
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("Authenticated account is unavailable");
        }
    }

    public record Enrollment(String secret, String provisioningUri) { }
    record Account(long id, String status, boolean mfaEnabled, Instant confirmedAt, String secretCiphertext) { }
}
