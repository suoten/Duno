package io.duno.server.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PermissionAuthorizationServiceTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService service = new PermissionAuthorizationService(jdbc);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void usesAuthenticatedPrincipalAndRequiresDatabaseGrant() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a"));
        when(jdbc.queryForObject(anyString(), eq(Integer.class),
                eq("alice"), eq("identity.user.read"))).thenReturn(1);

        assertDoesNotThrow(() -> service.requireCurrentUserPermission("identity.user.read"));
        verify(jdbc).queryForObject(anyString(), eq(Integer.class),
                eq("alice"), eq("identity.user.read"));
    }

    @Test
    void rejectsWhenPermissionIsNotGranted() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a"));
        when(jdbc.queryForObject(anyString(), eq(Integer.class),
                eq("alice"), eq("identity.user.manage"))).thenReturn(0);

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.requireCurrentUserPermission("identity.user.manage"));
    }

    @Test
    void rejectsBlankPermissionCodeBeforeDatabaseLookup() {
        assertThrows(IllegalArgumentException.class,
                () -> service.requireCurrentUserPermission("  "));
    }

    @Test
    void rejectsUnauthenticatedRequestBeforeDatabaseLookup() {
        assertThrows(IdentityAccessDeniedException.class,
                () -> service.requireCurrentUserPermission("identity.user.read"));
    }
}
