package io.duno.server.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Promotes a valid MFA challenge to a full application authentication.
 * Account state and active roles are reloaded from the database after factor verification;
 * no roles or user IDs are accepted from the caller.
 */
@Service
public class MfaLoginCompletionService {
    private static final int FALLBACK_SESSION_TTL_SECONDS = 30 * 60;

    private final JdbcTemplate jdbc;
    private final MfaChallengeSessionService challengeSessions;
    private final MfaLoginChallengeService challenges;
    private final SecurityContextRepository contextRepository;

    public MfaLoginCompletionService(
            JdbcTemplate jdbc,
            MfaChallengeSessionService challengeSessions,
            MfaLoginChallengeService challenges,
            SecurityContextRepository contextRepository) {
        this.jdbc = jdbc;
        this.challengeSessions = challengeSessions;
        this.challenges = challenges;
        this.contextRepository = contextRepository;
    }

    /**
     * Completes the challenge in the current server-side session.
     * Returns false for a rejected factor or an account that is no longer eligible.
     */
    public boolean complete(HttpServletRequest request, HttpServletResponse response, String code) {
        long userId = challengeSessions.requireChallengeUserId(request);
        if (!challenges.verify(userId, code)) {
            return false;
        }

        List<Account> accounts = jdbc.query("""
                SELECT id, username
                  FROM duno_user
                 WHERE id = ?
                   AND status = 'ACTIVE'
                   AND mfa_enabled = TRUE
                   AND mfa_confirmed_at IS NOT NULL
                   AND (locked_until IS NULL OR locked_until <= CURRENT_TIMESTAMP)
                """, (rs, rowNum) -> new Account(rs.getLong("id"), rs.getString("username")), userId);
        if (accounts.size() != 1) {
            challengeSessions.clear(request);
            return false;
        }

        Account account = accounts.get(0);
        List<GrantedAuthority> authorities = new ArrayList<>(jdbc.query("""
                SELECT r.role_code
                  FROM duno_user_role ur
                  JOIN duno_role r ON r.id = ur.role_id
                 WHERE ur.user_id = ?
                   AND r.status = 'ACTIVE'
                 ORDER BY r.role_code
                """, (rs, rowNum) -> new SimpleGrantedAuthority(
                "ROLE_" + rs.getString("role_code").toUpperCase()), account.id()));
        authorities.add(new SimpleGrantedAuthority(DunoUserDetailsService.MFA_COMPLETE_AUTHORITY));

        UserDetails principal = User.withUsername(account.username())
                .password("")
                .authorities(authorities)
                .build();

        // Rotate the session identifier after the privilege transition.
        HttpSession session = request.getSession(false);
        if (session == null) {
            SecurityContextHolder.clearContext();
            return false;
        }
        request.changeSessionId();
        session.removeAttribute(MfaChallengeSessionService.SESSION_ATTRIBUTE);
        int applicationTimeout = request.getServletContext().getSessionTimeout() * 60;
        session.setMaxInactiveInterval(applicationTimeout > 0
                ? applicationTimeout : FALLBACK_SESSION_TTL_SECONDS);

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, authorities));
        SecurityContextHolder.setContext(context);
        contextRepository.saveContext(context, request, response);
        return true;
    }

    private record Account(long id, String username) {
    }
}
