package io.duno.server.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

@Service
public class UserSessionRegistryService {
    private final JdbcTemplate jdbc;

    public UserSessionRegistryService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public static String digest(String sessionId) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(sessionId.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /**
     * Registers or refreshes a fully authenticated session. A revoked digest can
     * never be reactivated, including when a request races a revocation transaction.
     */
    @Transactional
    public boolean touch(String username, String sessionId, int maxInactiveSeconds,
                         String remoteAddress, String userAgent) {
        Long userId;
        try {
            userId = jdbc.queryForObject(
                    "SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                    Long.class, username);
        } catch (EmptyResultDataAccessException missing) {
            return false;
        }
        if (userId == null) return false;
        String hash = digest(sessionId);
        int ttl = maxInactiveSeconds > 0 ? maxInactiveSeconds : 1800;
        String agent = userAgent == null ? null : userAgent.substring(0, Math.min(512, userAgent.length()));
        int updated = jdbc.update("""
                INSERT INTO duno_user_session
                    (user_id, session_id_hash, expires_at, ip_address, user_agent)
                VALUES (?, ?, CURRENT_TIMESTAMP + (? * INTERVAL '1 second'), NULLIF(?, '')::inet, ?)
                ON CONFLICT (session_id_hash) DO UPDATE
                   SET last_seen_at = CURRENT_TIMESTAMP,
                       expires_at = EXCLUDED.expires_at,
                       ip_address = EXCLUDED.ip_address,
                       user_agent = EXCLUDED.user_agent
                 WHERE duno_user_session.user_id = EXCLUDED.user_id
                   AND duno_user_session.revoked_at IS NULL
                """, userId, hash, ttl, remoteAddress == null ? "" : remoteAddress, agent);
        return updated == 1;
    }

    public List<SessionView> list(String username, String currentSessionId) {
        return list(userId(username), currentSessionId);
    }

    @Transactional
    public boolean revoke(String username, String sessionHash) {
        return revoke(userId(username), sessionHash);
    }

    private long userId(String username) {
        try {
            return jdbc.queryForObject("SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                    Long.class, username);
        } catch (EmptyResultDataAccessException missing) {
            throw new org.springframework.security.access.AccessDeniedException("账户不可用");
        }
    }

    public List<SessionView> list(long userId, String currentSessionId) {
        String currentHash = digest(currentSessionId);
        return jdbc.query("""
                SELECT session_id_hash, created_at, last_seen_at, expires_at,
                       ip_address::text AS ip_address, user_agent, revoked_at,
                       session_id_hash = ? AS current_session
                  FROM duno_user_session
                 WHERE user_id = ?
                   AND expires_at > CURRENT_TIMESTAMP
                 ORDER BY last_seen_at DESC, id DESC
                """, (rs, rowNum) -> new SessionView(
                rs.getString("session_id_hash"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("last_seen_at").toInstant(),
                rs.getTimestamp("expires_at").toInstant(),
                rs.getString("ip_address"),
                rs.getString("user_agent"),
                rs.getTimestamp("revoked_at") != null,
                rs.getBoolean("current_session")), currentHash, userId);
    }

    @Transactional
    public boolean revoke(long userId, String sessionHash) {
        int changed = jdbc.update("""
                UPDATE duno_user_session
                   SET revoked_at = CURRENT_TIMESTAMP
                 WHERE user_id = ?
                   AND session_id_hash = ?
                   AND revoked_at IS NULL
                   AND expires_at > CURRENT_TIMESTAMP
                """, userId, sessionHash);
        if (changed == 1) {
            jdbc.update("""
                    INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                    VALUES ('USER_SESSION_REVOKED', ?, ?, jsonb_build_object('sessionHashPrefix', ?))
                    """, userId, userId, sessionHash.substring(0, 12));
        }
        return changed == 1;
    }

    /**
     * Deletes one bounded batch of expired/revoked session metadata. The row locks
     * are skipped across application instances so concurrent schedulers do not
     * block one another or delete the same rows.
     */
    public int purgeExpired(int retentionDays, int batchSize) {
        if (retentionDays < 1 || retentionDays > 3650) {
            throw new IllegalArgumentException("Session retention must be between 1 and 3650 days");
        }
        if (batchSize < 1 || batchSize > 5000) {
            throw new IllegalArgumentException("Session cleanup batch size must be between 1 and 5000");
        }
        return jdbc.update("""
                WITH expired AS (
                    SELECT id
                      FROM duno_user_session
                     WHERE expires_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 day')
                        OR (revoked_at IS NOT NULL
                            AND revoked_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 day'))
                     ORDER BY id
                     FOR UPDATE SKIP LOCKED
                     LIMIT ?
                )
                DELETE FROM duno_user_session s
                 USING expired
                 WHERE s.id = expired.id
                """, retentionDays, retentionDays, batchSize);
    }

    public boolean isRevoked(String sessionId) {
        Boolean revoked = jdbc.queryForObject("""
                SELECT revoked_at IS NOT NULL
                  FROM duno_user_session
                 WHERE session_id_hash = ?
                """, Boolean.class, digest(sessionId));
        return Boolean.TRUE.equals(revoked);
    }

    public record SessionView(String sessionToken, java.time.Instant createdAt,
                              java.time.Instant lastSeenAt, java.time.Instant expiresAt,
                              String ipAddress, String userAgent, boolean revoked, boolean current) {
    }
}
