package io.duno.server.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Database-backed throttling for MFA enrollment confirmation.
 * Failure updates commit independently so the caller can reject the code without
 * rolling back the security counter in its enrollment transaction.
 */
@Service
public class MfaEnrollmentAttemptService {
    private static final int MAX_FAILURES = 5;

    private final JdbcTemplate jdbc;

    public MfaEnrollmentAttemptService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Reserves one of the five confirmation attempts in its own transaction.
     * Reserving before checking the TOTP prevents concurrent requests from all
     * passing a read-only throttle check before any failure is recorded.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void reserveAttempt(long userId) {
        jdbc.update("""
                INSERT INTO duno_mfa_enrollment_attempt
                    (user_id, window_started_at, failed_attempts, locked_until)
                VALUES (?, CURRENT_TIMESTAMP, 0, NULL)
                ON CONFLICT (user_id) DO NOTHING
                """, userId);
        int reserved = jdbc.update("""
                UPDATE duno_mfa_enrollment_attempt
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
        if (reserved != 1) {
            jdbc.update("""
                    UPDATE duno_mfa_enrollment_attempt
                       SET locked_until = COALESCE(locked_until, CURRENT_TIMESTAMP + INTERVAL '15 minutes')
                     WHERE user_id = ? AND failed_attempts >= ?
                       AND window_started_at > CURRENT_TIMESTAMP - INTERVAL '15 minutes'
                    """, userId, MAX_FAILURES);
            throw new MfaEnrollmentRateLimitException();
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(long userId) {
        jdbc.update("""
                UPDATE duno_mfa_enrollment_attempt
                   SET locked_until = CASE
                           WHEN failed_attempts >= ?
                           THEN COALESCE(locked_until, CURRENT_TIMESTAMP + INTERVAL '15 minutes')
                           ELSE locked_until
                       END
                 WHERE user_id = ?
                """, MAX_FAILURES, userId);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('MFA_ENROLLMENT_FAILED', ?, ?, jsonb_build_object('reason', 'INVALID_CODE'))
                """, userId, userId);
    }


    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordSuccess(long userId) {
        jdbc.update("""
                UPDATE duno_mfa_enrollment_attempt
                   SET failed_attempts = 0,
                       window_started_at = CURRENT_TIMESTAMP,
                       locked_until = NULL
                 WHERE user_id = ?
                """, userId);
    }
}
