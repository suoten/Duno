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
    private final UserManagementService service = new UserManagementService(jdbc, authorization, encoder);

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
    void rejectsWeakActivationPasswordBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.activate("a".repeat(43), "weak"));
        verifyNoInteractions(jdbc, encoder);
    }
}
