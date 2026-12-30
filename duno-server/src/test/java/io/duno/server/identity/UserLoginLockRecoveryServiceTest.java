package io.duno.server.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UserLoginLockRecoveryServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final UserLoginLockRecoveryService service = new UserLoginLockRecoveryService(jdbc, authorization, dataScopes);

    @AfterEach
    void clearContext() { SecurityContextHolder.clearContext(); }

    private void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("operator", "n/a", List.of()));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator")))
                .thenReturn(1L);
    }

    private void account(String status, int failures, boolean locked) throws Exception {
        when(jdbc.queryForObject(contains("SELECT status, failed_login_count"), any(org.springframework.jdbc.core.RowMapper.class),
                eq(22L))).thenAnswer(invocation -> {
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString("status")).thenReturn(status);
            when(rs.getInt("failed_login_count")).thenReturn(failures);
            when(rs.getTimestamp("locked_until")).thenReturn(locked ? Timestamp.from(java.time.Instant.now()) : null);
            return ((org.springframework.jdbc.core.RowMapper<?>) invocation.getArgument(1)).mapRow(rs, 0);
        });
    }

    @Test
    void requiresDedicatedUnlockPermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Identity.USER_UNLOCK);
        assertThrows(IdentityAccessDeniedException.class, () -> service.unlock(22L));
        verifyNoInteractions(jdbc);
    }

    @Test
    void unlocksActiveAccountAndWritesAuditEvent() throws Exception {
        authenticate();
        account("ACTIVE", 5, true);
        when(jdbc.update(contains("SET failed_login_count = 0"), eq(22L))).thenReturn(1);
        when(jdbc.update(contains("USER_LOGIN_LOCK_RELEASED"), eq(1L), eq(22L), eq(5))).thenReturn(1);
        assertTrue(service.unlock(22L));
        verify(dataScopes).requireUserWithinCurrentScope(22L);
        verify(jdbc).update(contains("USER_LOGIN_LOCK_RELEASED"), eq(1L), eq(22L), eq(5));
    }

    @Test
    void isIdempotentWhenAccountHasNoLoginFailuresOrLock() throws Exception {
        authenticate();
        account("ACTIVE", 0, false);
        assertFalse(service.unlock(22L));
        verify(jdbc, never()).update(contains("SET failed_login_count = 0"), any(Object[].class));
    }

    @Test
    void neverReactivatesDisabledOrPendingAccounts() throws Exception {
        authenticate();
        account("DISABLED", 5, true);
        assertThrows(IdentityAccessDeniedException.class, () -> service.unlock(22L));
        verify(jdbc, never()).update(contains("SET failed_login_count = 0"), any(Object[].class));
    }
}
