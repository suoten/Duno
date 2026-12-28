package io.duno.server.security;

import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.event.AuthenticationFailureBadCredentialsEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.stereotype.Component;

/**
 * Applies an atomic database-backed login throttle.
 * A temporary lock is represented by locked_until; the account's administrative
 * status remains ACTIVE so expiry can restore login without manual intervention.
 */
@Component
public class LoginAttemptListener {
    private static final int MAX_FAILURES = 5;

    private final JdbcTemplate jdbc;

    public LoginAttemptListener(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @EventListener
    public void onAuthenticationFailure(AuthenticationFailureBadCredentialsEvent event) {
        String username = event.getAuthentication().getName();
        if (username == null || username.isBlank()) {
            return;
        }
        jdbc.update("""
                UPDATE duno_user
                   SET failed_login_count = CASE
                           WHEN locked_until IS NOT NULL AND locked_until <= CURRENT_TIMESTAMP THEN 1
                           ELSE failed_login_count + 1
                       END,
                       locked_until = CASE
                           WHEN locked_until IS NOT NULL AND locked_until <= CURRENT_TIMESTAMP THEN NULL
                           WHEN failed_login_count + 1 >= ? THEN CURRENT_TIMESTAMP + INTERVAL '15 minutes'
                           ELSE locked_until
                       END,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE username = ? AND status = 'ACTIVE'
                """, MAX_FAILURES, username);
    }

    @EventListener
    public void onAuthenticationSuccess(AuthenticationSuccessEvent event) {
        String username = event.getAuthentication().getName();
        if (username == null || username.isBlank()) {
            return;
        }
        jdbc.update("""
                UPDATE duno_user
                   SET failed_login_count = 0,
                       locked_until = NULL,
                       last_login_at = CURRENT_TIMESTAMP,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE username = ? AND status = 'ACTIVE' AND mfa_enabled = FALSE
                """, username);
    }
}
