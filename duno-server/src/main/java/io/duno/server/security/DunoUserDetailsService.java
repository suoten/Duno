package io.duno.server.security;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Loads account credentials and only currently active role authorities.
 * MFA-enabled accounts remain disabled until a complete second-factor flow exists.
 * Non-MFA accounts receive the explicit authority required by the application
 * security boundary; an MFA challenge principal never receives it.
 */
@Service
public class DunoUserDetailsService implements UserDetailsService {
    public static final String MFA_COMPLETE_AUTHORITY = "MFA_COMPLETE";

    private final JdbcTemplate jdbc;

    public DunoUserDetailsService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        Account account;
        try {
            account = jdbc.queryForObject("""
                    SELECT password_hash, status, mfa_enabled, locked_until
                      FROM duno_user
                     WHERE username = ?
                    """, (rs, rowNum) -> new Account(
                    rs.getString("password_hash"),
                    rs.getString("status"),
                    rs.getBoolean("mfa_enabled"),
                    rs.getTimestamp("locked_until")), username);
        } catch (EmptyResultDataAccessException notFound) {
            throw new UsernameNotFoundException("账户名或密码错误");
        }

        List<SimpleGrantedAuthority> roles = jdbc.query("""
                SELECT r.role_code
                  FROM duno_user_role ur
                  JOIN duno_role r ON r.id = ur.role_id
                  JOIN duno_user u ON u.id = ur.user_id
                 WHERE u.username = ?
                   AND r.status = 'ACTIVE'
                 ORDER BY r.role_code
                """, (rs, rowNum) -> new SimpleGrantedAuthority(
                "ROLE_" + rs.getString("role_code").toUpperCase()), username);

        List<GrantedAuthority> authorities = new ArrayList<>(roles);
        if (!account.mfaEnabled()) {
            authorities.add(new SimpleGrantedAuthority(MFA_COMPLETE_AUTHORITY));
        }

        boolean active = "ACTIVE".equals(account.status());
        boolean mfaReady = !account.mfaEnabled();
        boolean unlocked = account.lockedUntil() == null
                || !account.lockedUntil().toInstant().isAfter(Instant.now());

        return User.withUsername(username)
                .password(account.passwordHash())
                .authorities(authorities)
                .disabled(!active || !mfaReady)
                .accountLocked(!unlocked || "LOCKED".equals(account.status()))
                .build();
    }

    private record Account(String passwordHash, String status, boolean mfaEnabled, Timestamp lockedUntil) {
    }
}
