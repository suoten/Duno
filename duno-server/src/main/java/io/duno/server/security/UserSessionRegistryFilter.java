package io.duno.server.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Registers authenticated sessions and enforces cross-request revocation.
 * Runs after SecurityContext loading but before authorization.
 */
@Component
public class UserSessionRegistryFilter extends OncePerRequestFilter {
    private final UserSessionRegistryService sessions;

    public UserSessionRegistryFilter(UserSessionRegistryService sessions) {
        this.sessions = sessions;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        HttpSession session = request.getSession(false);
        if (authentication != null && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)
                && authentication.getAuthorities().stream().anyMatch(a ->
                DunoUserDetailsService.MFA_COMPLETE_AUTHORITY.equals(a.getAuthority()))
                && session != null) {
            boolean active = sessions.touch(authentication.getName(), session.getId(),
                    session.getMaxInactiveInterval(), request.getRemoteAddr(),
                    request.getHeader("User-Agent"));
            if (!active) {
                SecurityContextHolder.clearContext();
                try {
                    session.invalidate();
                } catch (IllegalStateException alreadyInvalidated) {
                    // Concurrent logout/revocation already invalidated the session.
                }
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Session has been revoked or is no longer active");
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
