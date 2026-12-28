package io.duno.server.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
    private static final String COMPLETION_IN_PROGRESS_ATTRIBUTE =
            MfaLoginCompletionService.class.getName() + ".COMPLETION_IN_PROGRESS";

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
     * Synchronization serializes completion attempts sharing the same HTTP session.
     */
    @Transactional
    public boolean complete(HttpServletRequest request, HttpServletResponse response, String code) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            throw new MfaChallengeRequiredException();
        }

        synchronized (session) {
            if (Boolean.TRUE.equals(session.getAttribute(COMPLETION_IN_PROGRESS_ATTRIBUTE))) {
                return false;
            }
            session.setAttribute(COMPLETION_IN_PROGRESS_ATTRIBUTE, Boolean.TRUE);
            boolean transactionManaged = TransactionSynchronizationManager.isSynchronizationActive();
            if (transactionManaged) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        try {
                            session.removeAttribute(COMPLETION_IN_PROGRESS_ATTRIBUTE);
                        } catch (IllegalStateException invalidated) {
                            // An ineligible challenge may invalidate the session before completion.
                        }
                    }
                });
            }
            try {
                return completeLocked(request, response, session, code);
            } finally {
                if (!transactionManaged) {
                    session.removeAttribute(COMPLETION_IN_PROGRESS_ATTRIBUTE);
                }
            }
        }
    }

    private boolean completeLocked(
            HttpServletRequest request, HttpServletResponse response, HttpSession session, String code) {
        long userId = challengeSessions.requireChallengeUserId(request);

        if (!isEligibleMfaAccount(userId)) {
                challengeSessions.clear(request);
                return false;
            }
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
                rollbackAcceptedFactor();
                return false;
            }

            Account account = accounts.get(0);

            // Re-check every security-sensitive account condition atomically at the
            // final promotion boundary. A concurrent disable/lock/MFA change must
            // prevent both the success audit and full-session promotion.
            int updated = jdbc.update("""
                    UPDATE duno_user
                       SET failed_login_count = 0,
                           locked_until = NULL,
                           last_login_at = CURRENT_TIMESTAMP,
                           updated_at = CURRENT_TIMESTAMP
                     WHERE id = ?
                       AND status = 'ACTIVE'
                       AND mfa_enabled = TRUE
                       AND mfa_confirmed_at IS NOT NULL
                       AND (locked_until IS NULL OR locked_until <= CURRENT_TIMESTAMP)
                    """, account.id());
            if (updated != 1) {
                challengeSessions.clear(request);
                rollbackAcceptedFactor();
                return false;
            }
            // Reset the MFA challenge throttle only after the account passes the
            // final eligibility guard; REQUIRED propagation keeps it in this login transaction.
            challenges.recordSuccessfulLogin(userId);
            // Read roles only after the guarded account update. Role assignment/revocation
            // locks the same user row, so this avoids promoting stale pre-revocation roles.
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

            jdbc.update("""
                    INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                    VALUES ('MFA_LOGIN_SUCCEEDED', ?, ?, jsonb_build_object('method', ?))
                    """, account.id(), account.id(),
                    code != null && code.matches("[0-9]{6}") ? "TOTP" : "RECOVERY_CODE");

            // The database transaction must commit before the restricted HTTP session
            // is promoted. Otherwise a commit failure could leave a full-auth session
            // backed by rolled-back MFA/login state.
            promoteAfterCommit(request, response, session, principal, authorities);
            return true;
    }

    private void promoteAfterCommit(
            HttpServletRequest request,
            HttpServletResponse response,
            HttpSession session,
            UserDetails principal,
            List<GrantedAuthority> authorities) {
        Runnable promotion = () -> {
            request.changeSessionId();
            session.removeAttribute(MfaChallengeSessionService.SESSION_ATTRIBUTE);
            int applicationTimeout = request.getServletContext().getSessionTimeout() * 60;
            session.setMaxInactiveInterval(applicationTimeout > 0
                    ? applicationTimeout : FALLBACK_SESSION_TTL_SECONDS);

            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, authorities));
            SecurityContextHolder.setContext(context);
            contextRepository.saveContext(context, request, response);
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    promotion.run();
                }
            });
        } else {
            // Allows focused unit tests to invoke the service without a Spring proxy.
            promotion.run();
        }
    }

    /**
     * Factor consumption (recovery code or TOTP replay step) participates in this
     * transaction. If account eligibility changes after factor verification, roll
     * those writes and the factor-verification audit back instead of burning a factor
     * for a login that can never be promoted.
     */
    private void rollbackAcceptedFactor() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
        }
    }

    private boolean isEligibleMfaAccount(long userId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*)
                  FROM duno_user
                 WHERE id = ?
                   AND status = 'ACTIVE'
                   AND mfa_enabled = TRUE
                   AND mfa_confirmed_at IS NOT NULL
                   AND (locked_until IS NULL OR locked_until <= CURRENT_TIMESTAMP)
                """, Integer.class, userId);
        return count != null && count == 1;
    }

    private record Account(long id, String username) {
    }
}
