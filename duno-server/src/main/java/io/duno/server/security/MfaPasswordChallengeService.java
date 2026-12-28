package io.duno.server.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * Verifies the primary credential for MFA-enabled accounts and creates only
 * a restricted MFA challenge session. It never grants application authorities.
 */
@Service
public class MfaPasswordChallengeService {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final MfaChallengeSessionService sessions;
    private volatile String dummyPasswordHash;

    public MfaPasswordChallengeService(
            JdbcTemplate jdbc, PasswordEncoder passwords, MfaChallengeSessionService sessions) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.sessions = sessions;
    }

    public void begin(String username, String password,
                      HttpServletRequest request, HttpServletResponse response) {
        if (username == null || username.isBlank() || password == null || password.isEmpty()) {
            throw new MfaAuthenticationException();
        }

        Account account;
        try {
            account = jdbc.queryForObject("""
                    SELECT id, username, password_hash, status, mfa_enabled,
                           mfa_confirmed_at, locked_until
                      FROM duno_user
                     WHERE username = ?
                    """, (rs, rowNum) -> new Account(
                    rs.getLong("id"), rs.getString("username"), rs.getString("password_hash"),
                    rs.getString("status"), rs.getBoolean("mfa_enabled"),
                    rs.getTimestamp("mfa_confirmed_at"),
                    rs.getTimestamp("locked_until")), username);
        } catch (EmptyResultDataAccessException missing) {
            // Perform one password-hash verification even for unknown usernames so
            // the public challenge endpoint does not become a cheap account oracle.
            passwords.matches(password, dummyPasswordHash());
            throw new MfaAuthenticationException();
        }

        // Always perform the expensive hash check before status/lock decisions.
        // This keeps locked and inactive accounts closer to the normal failure path.
        boolean passwordMatches = passwords.matches(password, account.passwordHash());
        boolean unlocked = account.lockedUntil() == null
                || !account.lockedUntil().toInstant().isAfter(Instant.now());
        if (!"ACTIVE".equals(account.status()) || !unlocked || !passwordMatches) {
            // Ordinary accounts are throttled by Spring Security's authentication
            // provider; only unlocked MFA accounts use this dedicated password-stage counter.
            if ("ACTIVE".equals(account.status()) && unlocked
                    && account.mfaEnabled() && !passwordMatches) {
                recordPasswordFailure(account.username());
            }
            throw new MfaAuthenticationException();
        }

        if (!account.mfaEnabled() || account.confirmedAt() == null) {
            throw new MfaAuthenticationException();
        }

        sessions.begin(request, response, account.id(), account.username());
    }

    private String dummyPasswordHash() {
        String current = dummyPasswordHash;
        if (current == null) {
            synchronized (this) {
                current = dummyPasswordHash;
                if (current == null) {
                    current = passwords.encode("duno-mfa-timing-padding-" + UUID.randomUUID());
                    dummyPasswordHash = current;
                }
            }
        }
        return current;
    }

    private void recordPasswordFailure(String username) {
        jdbc.update("""
                UPDATE duno_user
                   SET failed_login_count = CASE
                           WHEN locked_until IS NOT NULL AND locked_until <= CURRENT_TIMESTAMP THEN 1
                           ELSE failed_login_count + 1
                       END,
                       locked_until = CASE
                           WHEN locked_until IS NOT NULL AND locked_until <= CURRENT_TIMESTAMP THEN NULL
                           WHEN failed_login_count + 1 >= 5 THEN CURRENT_TIMESTAMP + INTERVAL '15 minutes'
                           ELSE locked_until
                       END,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE username = ? AND status = 'ACTIVE'
                   AND (locked_until IS NULL OR locked_until <= CURRENT_TIMESTAMP)
                """, username);
    }

    private record Account(long id, String username, String passwordHash, String status,
                          boolean mfaEnabled, Timestamp confirmedAt, Timestamp lockedUntil) {
    }
}
