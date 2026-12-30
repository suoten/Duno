package io.duno.server.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UserManagementServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final UserManagementService service = new UserManagementService(jdbc, authorization, encoder, dataScopes);

    @AfterEach
    void clearContext() { SecurityContextHolder.clearContext(); }

    private void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("operator", "n/a", java.util.List.of()));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("operator")))
                .thenReturn(1L);
    }

    @Test
    void permissionGateRunsBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Identity.USER_MANAGE);
        assertThrows(IdentityAccessDeniedException.class,
                () -> service.create("new.user", "New User", null));
        verifyNoInteractions(jdbc, encoder);
    }

    @Test
    void validatesInputBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.create(" ", "New User", null));
        assertThrows(IllegalArgumentException.class, () -> service.create("new.user", " ", null));
        assertThrows(IllegalArgumentException.class, () -> service.create("new.user", "New User", 0L));
        verifyNoInteractions(jdbc, encoder);
    }

    @Test
    void createsPendingUserAndAuditsWithoutExposingSetupToken() {
        authenticate();
        when(encoder.encode(anyString())).thenReturn("bcrypt-hash");
        when(jdbc.queryForObject(contains("INSERT INTO duno_user"), eq(Long.class),
                eq("new.user"), eq("bcrypt-hash"), eq("New User"), isNull(), anyString())).thenReturn(22L);
        when(jdbc.update(contains("INSERT INTO duno_security_event"), eq(1L), eq(22L), eq("new.user")))
                .thenReturn(1);

        UserManagementService.CreatedUser created = service.create("new.user", "New User", null);
        assertEquals(22L, created.userId());
        assertEquals(24, created.expiresInHours());
        assertNotNull(created.setupToken());
        assertTrue(created.setupToken().length() >= 40);
        verify(encoder).encode(anyString());
        verify(jdbc).update(contains("INSERT INTO duno_security_event"), eq(1L), eq(22L), eq("new.user"));
    }

    @Test
    void profileUpdateIsIdempotent() {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user WHERE id"), eq(Long.class), eq(22L)))
                .thenReturn(22L);
        when(jdbc.update(contains("UPDATE duno_user SET display_name"), eq("New Name"), eq(22L), eq("New Name")))
                .thenReturn(0);
        assertFalse(service.updateProfile(22L, "New Name"));
        verify(jdbc, never()).update(contains("INSERT INTO duno_security_event"), any(Object[].class));
    }

    @Test
    void activatesAccountAndConsumesTokenAfterValidSetup() throws Exception {
        when(jdbc.queryForObject(contains("SELECT id, status"), any(org.springframework.jdbc.core.RowMapper.class),
                anyString())).thenAnswer(invocation -> {
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getLong("id")).thenReturn(22L);
            when(rs.getString("status")).thenReturn("PENDING");
            return ((org.springframework.jdbc.core.RowMapper<?>) invocation.getArgument(1)).mapRow(rs, 0);
        });
        when(encoder.encode("A-very-strong-password")).thenReturn("new-bcrypt-hash");
        when(jdbc.update(contains("UPDATE duno_user"), eq("new-bcrypt-hash"), eq(22L))).thenReturn(1);

        assertDoesNotThrow(() -> service.activate("A".repeat(43), "A-very-strong-password"));
        verify(jdbc).update(contains("setup_token_used_at = CURRENT_TIMESTAMP"), eq("new-bcrypt-hash"), eq(22L));
        verify(jdbc).update(contains("USER_ACTIVATED"), eq(22L));
    }

    @Test
    void reissuesSetupTokenOnlyForPendingAccountAndAuditsRotation() throws Exception {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id, status FROM duno_user"), any(org.springframework.jdbc.core.RowMapper.class),
                eq(22L))).thenAnswer(invocation -> {
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getLong("id")).thenReturn(22L);
            when(rs.getString("status")).thenReturn("PENDING");
            return ((org.springframework.jdbc.core.RowMapper<?>) invocation.getArgument(1)).mapRow(rs, 0);
        });
        when(jdbc.update(contains("UPDATE duno_user"), anyString(), eq(22L))).thenReturn(1);

        UserManagementService.CreatedUser created = service.reissueSetupToken(22L);
        assertEquals(22L, created.userId());
        assertEquals(24, created.expiresInHours());
        assertNotNull(created.setupToken());
        verify(jdbc).update(contains("USER_SETUP_TOKEN_REISSUED"), eq(1L), eq(22L));
    }

    @Test
    void rejectsSetupTokenRotationForActiveAccount() throws Exception {
        authenticate();
        when(jdbc.queryForObject(contains("SELECT id, status FROM duno_user"), any(org.springframework.jdbc.core.RowMapper.class),
                eq(22L))).thenAnswer(invocation -> {
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getLong("id")).thenReturn(22L);
            when(rs.getString("status")).thenReturn("ACTIVE");
            return ((org.springframework.jdbc.core.RowMapper<?>) invocation.getArgument(1)).mapRow(rs, 0);
        });
        assertThrows(IllegalArgumentException.class, () -> service.reissueSetupToken(22L));
        verify(jdbc, never()).update(contains("setup_token_hash = ?"), any(Object[].class));
    }

    @Test
    void rejectsWeakActivationPasswordBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.activate("a".repeat(43), "weak"));
        verifyNoInteractions(jdbc, encoder);
    }
}
