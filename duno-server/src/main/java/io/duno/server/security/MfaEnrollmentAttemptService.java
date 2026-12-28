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

    public void assertAllowed(long userId) {
        Boolean locked = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM duno_mfa_enrollment_attempt
                     WHERE user_id = ? AND locked_until > CURRENT_TIMESTAMP
                )
                """, Boolean.class, userId);
        if (Boolean.TRUE.equals(locked)) {
            throw new MfaEnrollmentRateLimitException();
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(long userId) {
        jdbc.update("""
                INSERT INTO duno_mfa_enrollment_attempt
                    (user_id, window_started_at, failed_attempts, locked_until)
                VALUES (?, CURRENT_TIMESTAMP, 1, NULL)
                ON CONFLICT (user_id) DO UPDATE
                   SET window_started_at = CASE
                           WHEN duno_mfa_enrollment_attempt.window_started_at
                                <= CURRENT_TIMESTAMP - INTERVAL '15 minutes'
                           THEN CURRENT_TIMESTAMP
                           ELSE duno_mfa_enrollment_attempt.window_started_at
                       END,
                       failed_attempts = CASE
                           WHEN duno_mfa_enrollment_attempt.window_started_at
                                <= CURRENT_TIMESTAMP - INTERVAL '15 minutes'
                           THEN 1
                           ELSE LEAST(duno_mfa_enrollment_attempt.failed_attempts + 1, ?)
                       END,
                       locked_until = CASE
                           WHEN duno_mfa_enrollment_attempt.window_started_at
                                <= CURRENT_TIMESTAMP - INTERVAL '15 minutes'
                           THEN NULL
                           WHEN duno_mfa_enrollment_attempt.failed_attempts + 1 >= ?
                           THEN COALESCE(duno_mfa_enrollment_attempt.locked_until,
                                         CURRENT_TIMESTAMP + INTERVAL '15 minutes')
                           ELSE duno_mfa_enrollment_attempt.locked_until
                       END
                """, userId, MAX_FAILURES, MAX_FAILURES);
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
