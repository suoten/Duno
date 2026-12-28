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

    public MfaRecoveryCodeManagementService(
            JdbcTemplate jdbc,
            MfaLoginChallengeService challenges,
            MfaRecoveryCodeService recoveryCodes) {
        this.jdbc = jdbc;
        this.challenges = challenges;
        this.recoveryCodes = recoveryCodes;
    }

    @Transactional
    public List<String> rotate(String username, String factor) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("Authenticated account is required");
        }

        long userId;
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
            userId = id;
        } catch (EmptyResultDataAccessException unavailable) {
            throw new IllegalStateException("MFA is not active for this account");
        }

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
}
