package io.duno.server.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persistent per-account throttling for the MFA login challenge.
 * Challenge reservations are persisted independently so parallel requests and application instances share one budget.
 */
@Service
public class MfaLoginAttemptService {
    private static final int MAX_FAILURES = 5;

    private final JdbcTemplate jdbc;

    public MfaLoginAttemptService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Atomically reserves one of five challenge verifications.
     * The reservation commits independently from the caller's login transaction.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void reserveAttempt(long userId) {
        if (userId < 1) throw new IllegalArgumentException("MFA user ID must be positive");
        jdbc.update("""
                INSERT INTO duno_mfa_login_attempt
                    (user_id, window_started_at, failed_attempts, locked_until)
                VALUES (?, CURRENT_TIMESTAMP, 0, NULL)
                ON CONFLICT (user_id) DO NOTHING
                """, userId);
        int reserved = jdbc.update("""
                UPDATE duno_mfa_login_attempt
                   SET window_started_at = CASE
                           WHEN window_started_at <= CURRENT_TIMESTAMP - INTERVAL '15 minutes'
                           THEN CURRENT_TIMESTAMP ELSE window_started_at END,
                       failed_attempts = CASE
                           WHEN window_started_at <= CURRENT_TIMESTAMP - INTERVAL '15 minutes'
                           THEN 1 ELSE failed_attempts + 1 END,
                       locked_until = CASE
                           WHEN window_started_at <= CURRENT_TIMESTAMP - INTERVAL '15 minutes'
                           THEN NULL ELSE locked_until END
                 WHERE user_id = ?
                   AND (locked_until IS NULL OR locked_until <= CURRENT_TIMESTAMP)
                   AND (window_started_at <= CURRENT_TIMESTAMP - INTERVAL '15 minutes'
                        OR failed_attempts < ?)
                """, userId, MAX_FAILURES);
        if (reserved != 1) throw new MfaLoginRateLimitException();
    }

    /** Records a rejected challenge and locks the account after its fifth reserved failure. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(long userId) {
        if (userId < 1) throw new IllegalArgumentException("MFA user ID must be positive");
        jdbc.update("""
                UPDATE duno_mfa_login_attempt
                   SET locked_until = CASE
                           WHEN failed_attempts >= ?
                           THEN COALESCE(locked_until, CURRENT_TIMESTAMP + INTERVAL '15 minutes')
                           ELSE locked_until
                       END
                 WHERE user_id = ?
                """, MAX_FAILURES, userId);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('MFA_LOGIN_FAILED', ?, ?, jsonb_build_object('reason', 'INVALID_CHALLENGE'))
                """, userId, userId);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordSuccess(long userId) {
        if (userId < 1) throw new IllegalArgumentException("MFA user ID must be positive");
        jdbc.update("""
                UPDATE duno_mfa_login_attempt
                   SET failed_attempts = 0,
                       window_started_at = CURRENT_TIMESTAMP,
                       locked_until = NULL
                 WHERE user_id = ?
                """, userId);
    }
}
