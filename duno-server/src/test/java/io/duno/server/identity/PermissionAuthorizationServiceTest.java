package io.duno.server.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import org.mockito.ArgumentCaptor;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        when(jdbc.queryForObject(anyString(), eq(Integer.class),
                eq("alice"), eq("identity.user.read"))).thenReturn(1);

        assertDoesNotThrow(() -> service.requireCurrentUserPermission("identity.user.read"));
        verify(jdbc).queryForObject(anyString(), eq(Integer.class),
                eq("alice"), eq("identity.user.read"));
    }

    @Test
    void rejectsWhenPermissionIsNotGranted() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        when(jdbc.queryForObject(anyString(), eq(Integer.class),
                eq("alice"), eq("identity.user.manage"))).thenReturn(0);

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.requireCurrentUserPermission("identity.user.manage"));
    }

    @Test
    void permissionLookupRequiresAnActiveRoleInTheDatabase() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of()));
        when(jdbc.queryForObject(anyString(), eq(Integer.class),
                eq("alice"), eq("identity.user.read"))).thenReturn(1);

        service.requireCurrentUserPermission("identity.user.read");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(sql.capture(), eq(Integer.class),
                eq("alice"), eq("identity.user.read"));
        assertTrue(sql.getValue().contains("JOIN duno_role r ON r.id = ur.role_id"));
        assertTrue(sql.getValue().contains("r.status = 'ACTIVE'"));
    }

    @Test
    void rejectsBlankAndNullPermissionCodesBeforeDatabaseLookup() {
        assertThrows(IllegalArgumentException.class,
                () -> service.requireCurrentUserPermission("  "));
        assertThrows(IllegalArgumentException.class,
                () -> service.requireCurrentUserPermission(null));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsUnauthenticatedRequestBeforeDatabaseLookup() {
        assertThrows(IdentityAccessDeniedException.class,
                () -> service.requireCurrentUserPermission("identity.user.read"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsSpringAnonymousAuthenticationBeforeDatabaseLookup() {
        SecurityContextHolder.getContext().setAuthentication(
                new AnonymousAuthenticationToken("test-key", "anonymousUser",
                        List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.requireCurrentUserPermission("identity.user.read"));
        verifyNoInteractions(jdbc);
    }
}
