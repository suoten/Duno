package io.duno.server.security;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** Issues high-entropy recovery codes and stores only one-way SHA-256 digests. */
@Service
public class MfaRecoveryCodeService {
    private static final int CODE_COUNT = 10;
    private static final int RANDOM_BYTES = 24;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;

    public MfaRecoveryCodeService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Returns plaintext codes exactly once; callers must never persist or log this result. */
    @Transactional
    public int revokeAll(long userId) {
        if (userId < 1) throw new IllegalArgumentException("userId must be positive");
        return jdbc.update("""
                UPDATE duno_mfa_recovery_code
                   SET revoked_at = CURRENT_TIMESTAMP
                 WHERE user_id = ?
                   AND used_at IS NULL
                   AND revoked_at IS NULL
                """, userId);
    }

    @Transactional
    public List<String> rotate(long userId) {
        requireUserId(userId);
        try {
            jdbc.queryForObject("""
                    SELECT id FROM duno_user
                     WHERE id = ? AND status = 'ACTIVE'
                       AND mfa_enabled = TRUE AND mfa_confirmed_at IS NOT NULL
                     FOR UPDATE
                    """, Long.class, userId);
        } catch (EmptyResultDataAccessException unavailable) {
            throw new IllegalStateException("MFA must be enabled and confirmed before recovery codes can be issued");
        }

        jdbc.update("""
                UPDATE duno_mfa_recovery_code
                   SET revoked_at = CURRENT_TIMESTAMP
                 WHERE user_id = ? AND used_at IS NULL AND revoked_at IS NULL
                """, userId);

        List<String> codes = new ArrayList<>(CODE_COUNT);
        for (int i = 0; i < CODE_COUNT; i++) {
            byte[] random = new byte[RANDOM_BYTES];
            RANDOM.nextBytes(random);
            String code = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            jdbc.update("""
                    INSERT INTO duno_mfa_recovery_code (user_id, code_hash)
                    VALUES (?, ?)
                    """, userId, hash(code));
            codes.add(code);
        }
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('MFA_RECOVERY_CODES_ROTATED', ?, ?, jsonb_build_object('codeCount', ?))
                """, userId, userId, CODE_COUNT);
        return List.copyOf(codes);
    }

    /** Atomic conditional UPDATE ensures only an active, MFA-protected account can consume a code once. */
    @Transactional
    public boolean consume(long userId, String code) {
        requireUserId(userId);
        if (code == null || code.length() != 32 || !code.matches("[A-Za-z0-9_-]{32}")) {
            return false;
        }
        int changed = jdbc.update("""
                UPDATE duno_mfa_recovery_code recovery
                   SET used_at = CURRENT_TIMESTAMP
                 WHERE recovery.user_id = ? AND recovery.code_hash = ?
                   AND recovery.used_at IS NULL AND recovery.revoked_at IS NULL
                   AND EXISTS (
                       SELECT 1 FROM duno_user account
                        WHERE account.id = recovery.user_id
                          AND account.status = 'ACTIVE'
                          AND account.mfa_enabled = TRUE
                          AND account.mfa_confirmed_at IS NOT NULL
                   )
                """, userId, hash(code));
        if (changed == 1) {
            jdbc.update("""
                    INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                    VALUES ('MFA_RECOVERY_CODE_USED', ?, ?, '{}'::jsonb)
                    """, userId, userId);
            return true;
        }
        return false;
    }

    private static void requireUserId(long userId) {
        if (userId < 1) throw new IllegalArgumentException("MFA user ID must be positive");
    }

    private static String hash(String code) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(code.getBytes(StandardCharsets.US_ASCII));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
