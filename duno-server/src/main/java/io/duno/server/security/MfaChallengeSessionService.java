package io.duno.server.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Service;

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

    private final SecurityContextRepository contextRepository;

    public MfaChallengeSessionService(SecurityContextRepository contextRepository) {
        this.contextRepository = contextRepository;
    }

    public void begin(HttpServletRequest request, HttpServletResponse response, long userId, String username) {
        if (userId < 1 || username == null || username.isBlank()) {
            throw new IllegalArgumentException("A valid MFA account is required");
        }

        // Destroy any pre-authentication session before creating the restricted session.
        HttpSession previous = request.getSession(false);
        if (previous != null) {
            previous.invalidate();
        }
        HttpSession session = request.getSession(true);
        session.setMaxInactiveInterval(CHALLENGE_TTL_SECONDS);

        ChallengePrincipal principal = new ChallengePrincipal(
                userId, username, UUID.randomUUID().toString(),
                Instant.now().plusSeconds(CHALLENGE_TTL_SECONDS).toEpochMilli());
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
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication.getAuthorities().size() != 1
                || !authentication.getAuthorities().contains(new SimpleGrantedAuthority(AUTHORITY))
                || !(authentication.getPrincipal() instanceof ChallengePrincipal principal)) {
            throw new MfaChallengeRequiredException();
        }

        HttpSession session = request.getSession(false);
        Object stored = session == null ? null : session.getAttribute(SESSION_ATTRIBUTE);
        if (!principal.equals(stored) || principal.expiresAtEpochMillis() <= Instant.now().toEpochMilli()) {
            SecurityContextHolder.clearContext();
            // A concurrent request may have completed MFA and promoted this same
            // session while this request was waiting on the session monitor. Reject
            // its stale challenge context, but never invalidate the now-full session.
            if (session != null && !hasFullAuthentication(session)) {
                session.invalidate();
            }
            throw new MfaChallengeRequiredException();
        }
        return principal.userId();
    }

    private boolean hasFullAuthentication(HttpSession session) {
        Object value = session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        if (!(value instanceof SecurityContext context) || context.getAuthentication() == null) {
            return false;
        }
        return context.getAuthentication().getAuthorities().stream()
                .anyMatch(authority -> DunoUserDetailsService.MFA_COMPLETE_AUTHORITY
                        .equals(authority.getAuthority()));
    }

    /** Clears the restricted context; callers must establish a fresh full authentication separately. */
    public void clear(HttpServletRequest request) {
        SecurityContextHolder.clearContext();
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
    }

    public record ChallengePrincipal(
            long userId, String username, String challengeId, long expiresAtEpochMillis)
            implements Serializable {
        private static final long serialVersionUID = 1L;
    }
}
