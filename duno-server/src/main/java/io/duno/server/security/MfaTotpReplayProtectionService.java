package io.duno.server.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Atomically consumes an accepted TOTP time step so it cannot be replayed. */
@Service
public class MfaTotpReplayProtectionService {
    private final JdbcTemplate jdbc;

    public MfaTotpReplayProtectionService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public boolean consumeStep(long userId, long timeStep) {
        if (userId < 1 || timeStep < 0) {
            throw new IllegalArgumentException("MFA user and time step must be valid");
        }
        return jdbc.update("""
                UPDATE duno_user
                   SET mfa_last_used_step = ?, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ?
                   AND status = 'ACTIVE'
                   AND mfa_enabled = TRUE
                   AND mfa_confirmed_at IS NOT NULL
                   AND (mfa_last_used_step IS NULL OR mfa_last_used_step < ?)
                """, timeStep, userId, timeStep) == 1;
    }
}
