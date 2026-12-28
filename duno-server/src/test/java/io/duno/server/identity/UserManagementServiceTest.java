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
                () -> service.create("new.user", "New User", "Long-Initial-Password", null));
        verifyNoInteractions(jdbc, encoder);
    }

    @Test
    void validatesInputBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.create(" ", "New User", "Long-Initial-Password", null));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("new.user", "New User", "short", null));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("new.user", "New User", "Long-Initial-Password", 0L));
        verifyNoInteractions(jdbc, encoder);
    }

    @Test
    void createsPendingUserWithEncodedPasswordAndAudit() {
        authenticate();
        when(encoder.encode("Long-Initial-Password")).thenReturn("bcrypt-hash");
        when(jdbc.queryForObject(contains("INSERT INTO duno_user"), eq(Long.class),
                eq("new.user"), eq("bcrypt-hash"), eq("New User"), isNull())).thenReturn(22L);
        when(jdbc.update(contains("INSERT INTO duno_security_event"), eq(1L), eq(22L), eq("new.user")))
                .thenReturn(1);

        assertEquals(22L, service.create("new.user", "New User", "Long-Initial-Password", null));
        verify(encoder).encode("Long-Initial-Password");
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
}
