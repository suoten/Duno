package io.duno.server.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings({"rawtypes", "unchecked"})
class DunoUserDetailsServiceTest {
    private JdbcTemplate jdbc;
    private DunoUserDetailsService service;
    private ResultSet accountRow;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = mock(JdbcTemplate.class);
        service = new DunoUserDetailsService(jdbc);
        accountRow = mock(ResultSet.class);
        when(accountRow.getString("password_hash")).thenReturn("$2a$12$encoded");
        when(accountRow.getString("status")).thenReturn("ACTIVE");
        when(accountRow.getBoolean("mfa_enabled")).thenReturn(false);
        when(accountRow.getTimestamp("locked_until")).thenReturn(null);

        when(jdbc.queryForObject(anyString(), any(RowMapper.class), eq("alice")))
                .thenAnswer(invocation -> ((RowMapper) invocation.getArgument(1)).mapRow(accountRow, 0));
        when(jdbc.query(anyString(), any(RowMapper.class), eq("alice")))
                .thenReturn(List.of());
    }

    @Test
    void activeAccountWithoutMfaCanAuthenticateAndReceivesCompletionAuthority() {
        UserDetails user = service.loadUserByUsername("alice");

        assertTrue(user.isEnabled());
        assertTrue(user.isAccountNonLocked());
        assertEquals("$2a$12$encoded", user.getPassword());
        assertTrue(user.getAuthorities().stream()
                .anyMatch(authority -> authority.getAuthority().equals(DunoUserDetailsService.MFA_COMPLETE_AUTHORITY)));
    }

    @Test
    void onlyActiveRolesAreLoadedAsAuthorities() {
        service.loadUserByUsername("alice");

        verify(jdbc).query(argThat(sql -> sql.contains("r.status = 'ACTIVE'")),
                any(RowMapper.class), eq("alice"));
    }

    @Test
    void disabledAccountCannotAuthenticate() throws Exception {
        when(accountRow.getString("status")).thenReturn("DISABLED");

        UserDetails user = service.loadUserByUsername("alice");

        assertFalse(user.isEnabled());
    }

    @Test
    void mfaEnabledAccountRemainsDisabledAndDoesNotReceiveCompletionAuthority() throws Exception {
        when(accountRow.getBoolean("mfa_enabled")).thenReturn(true);

        UserDetails user = service.loadUserByUsername("alice");

        assertFalse(user.isEnabled());
        assertFalse(user.getAuthorities().stream()
                .anyMatch(authority -> authority.getAuthority().equals(DunoUserDetailsService.MFA_COMPLETE_AUTHORITY)));
    }

    @Test
    void manuallyLockedAccountCannotAuthenticate() throws Exception {
        when(accountRow.getString("status")).thenReturn("LOCKED");

        UserDetails user = service.loadUserByUsername("alice");

        assertFalse(user.isAccountNonLocked());
    }

    @Test
    void accountWithFutureTemporaryLockCannotAuthenticate() throws Exception {
        when(accountRow.getTimestamp("locked_until"))
                .thenReturn(Timestamp.from(Instant.now().plusSeconds(300)));

        UserDetails user = service.loadUserByUsername("alice");

        assertFalse(user.isAccountNonLocked());
    }

    @Test
    void unknownAccountUsesGenericAuthenticationError() {
        when(jdbc.queryForObject(anyString(), any(RowMapper.class), eq("alice")))
                .thenThrow(new org.springframework.dao.EmptyResultDataAccessException(1));

        assertThrows(UsernameNotFoundException.class, () -> service.loadUserByUsername("alice"));
    }
}
