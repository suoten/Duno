package io.duno.server.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.Serializable;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Establishes a short-lived, server-side MFA-only authentication state.
 * The context is explicitly saved so the challenge survives the next HTTP request.
 */
@Service
public class MfaChallengeSessionService {
    public static final String SESSION_ATTRIBUTE = MfaChallengeSessionService.class.getName() + ".CHALLENGE";
    public static final String AUTHORITY = "MFA_CHALLENGE";
    private static final int CHALLENGE_TTL_SECONDS = 5 * 60;

    private final JdbcTemplate jdbc;
    private final SecurityContextRepository contextRepository;

    public MfaChallengeSessionService(JdbcTemplate jdbc, SecurityContextRepository contextRepository) {
        this.jdbc = jdbc;
        this.contextRepository = contextRepository;
    }

    @Transactional
    public void begin(HttpServletRequest request, HttpServletResponse response, long userId, String username) {
        if (userId < 1 || username == null || username.isBlank()) {
            throw new IllegalArgumentException("A valid MFA account is required");
        }

        Instant expiresAt = Instant.now().plusSeconds(CHALLENGE_TTL_SECONDS);
        String challengeId = UUID.randomUUID().toString();

        // Keep only a short history so expired challenges do not accumulate forever.
        jdbc.update("""
                DELETE FROM duno_mfa_login_challenge
                 WHERE expires_at <= CURRENT_TIMESTAMP - INTERVAL '1 day'
                """);
        int inserted = jdbc.update("""
                INSERT INTO duno_mfa_login_challenge (challenge_id, user_id, expires_at)
                VALUES (?, ?, ?)
                """, UUID.fromString(challengeId), userId, java.sql.Timestamp.from(expiresAt));
        if (inserted != 1) {
            throw new IllegalStateException("Unable to create MFA login challenge");
        }

        // Destroy any pre-authentication session only after the challenge is persisted.
        HttpSession previous = request.getSession(false);
        if (previous != null) {
            previous.invalidate();
        }
        HttpSession session = request.getSession(true);
        session.setMaxInactiveInterval(CHALLENGE_TTL_SECONDS);

        ChallengePrincipal principal = new ChallengePrincipal(
                userId, username, challengeId, expiresAt.toEpochMilli());
        session.setAttribute(SESSION_ATTRIBUTE, principal);

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(
                principal, null, List.of(new SimpleGrantedAuthority(AUTHORITY))));
        SecurityContextHolder.setContext(context);
        // Persist using the same repository configured on the Spring Security filter chain.
        contextRepository.saveContext(context, request, response);
    }

    /**
     * Returns the account ID only when the current SecurityContext and server-side
     * session both contain the same unexpired challenge principal.
     */
    public long requireChallengeUserId(HttpServletRequest request) {
        return requireChallenge(request).userId();
    }

    public ChallengePrincipal requireChallenge(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication.getAuthorities().size() != 1
                || !authentication.getAuthorities().contains(new SimpleGrantedAuthority(AUTHORITY))
                || !(authentication.getPrincipal() instanceof ChallengePrincipal principal)) {
            throw new MfaChallengeRequiredException();
        }

        HttpSession session = request.getSession(false);
        Object stored;
        try {
            stored = session == null ? null : session.getAttribute(SESSION_ATTRIBUTE);
        } catch (IllegalStateException invalidated) {
            SecurityContextHolder.clearContext();
            throw new MfaChallengeRequiredException();
        }
        if (!principal.equals(stored) || principal.expiresAtEpochMillis() <= Instant.now().toEpochMilli()) {
            SecurityContextHolder.clearContext();
            try {
                if (session != null && !hasFullAuthentication(session)) {
                    session.invalidate();
                }
            } catch (IllegalStateException alreadyInvalidated) {
                // Session invalidation is idempotent from the authentication boundary's perspective.
            }
            throw new MfaChallengeRequiredException();
        }
        return principal;
    }

    private boolean hasFullAuthentication(HttpSession session) {
        try {
            Object value = session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
            if (!(value instanceof SecurityContext context) || context.getAuthentication() == null) {
                return false;
            }
            return context.getAuthentication().getAuthorities().stream()
                    .anyMatch(authority -> DunoUserDetailsService.MFA_COMPLETE_AUTHORITY
                            .equals(authority.getAuthority()));
        } catch (IllegalStateException invalidated) {
            return false;
        }
    }

    /** Clears the restricted context; callers must establish a fresh full authentication separately. */
    public void clear(HttpServletRequest request) {
        SecurityContextHolder.clearContext();
        HttpSession session = request.getSession(false);
        if (session != null) {
            try {
                session.invalidate();
            } catch (IllegalStateException alreadyInvalidated) {
                // The session is already unusable.
            }
        }
    }

    public record ChallengePrincipal(
            long userId, String username, String challengeId, long expiresAtEpochMillis)
            implements Serializable {
        private static final long serialVersionUID = 1L;
    }
}
