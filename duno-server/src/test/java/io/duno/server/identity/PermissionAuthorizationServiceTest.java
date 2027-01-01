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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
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

    @Test
    void currentUserPermissionsReturnsEveryGrantedPermissionForTheActivePrincipal() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of()));
        when(jdbc.queryForList(anyString(), eq(String.class), eq("alice")))
                .thenReturn(List.of("identity.user.read", "data.invoice_record.create"));

        var granted = service.currentUserPermissions();

        assertEquals(java.util.Set.of("identity.user.read", "data.invoice_record.create"), granted);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForList(sql.capture(), eq(String.class), eq("alice"));
        assertTrue(sql.getValue().contains("u.status = 'ACTIVE'"));
        assertTrue(sql.getValue().contains("r.status = 'ACTIVE'"));
        assertTrue(sql.getValue().contains("SELECT DISTINCT p.permission_code"));
    }

    @Test
    void currentUserPermissionsReturnsEmptyForAnonymousPrincipalWithoutQueryingDatabase() {
        assertEquals(java.util.Set.of(), service.currentUserPermissions());
        verifyNoInteractions(jdbc);
    }

    @Test
    void currentUserPermissionsUsesOneBoundedQueryForServerSuppliedCandidates() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of()));
        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class)))
                .thenReturn(List.of("identity.user.read", "audit.event.read"));

        var granted = service.currentUserPermissions(List.of(
                "identity.user.read", "audit.event.read", "security.role.read"));

        assertEquals(java.util.Set.of("identity.user.read", "audit.event.read"), granted);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForList(sql.capture(), eq(String.class), any(Object[].class));
        assertTrue(sql.getValue().contains("u.status = 'ACTIVE'"));
        assertTrue(sql.getValue().contains("r.status = 'ACTIVE'"));
        assertTrue(sql.getValue().contains("p.permission_code IN (?, ?, ?)"));
    }

    @Test
    void currentUserPermissionsReturnsEmptyForAnonymousAndRejectsInvalidCandidates() {
        assertEquals(java.util.Set.of(), service.currentUserPermissions(List.of("identity.user.read")));
        assertThrows(IllegalArgumentException.class, () -> service.currentUserPermissions(List.of(" ")));
        verifyNoInteractions(jdbc);
    }

    @Test
    void fieldPermissionLookupReturnsGrantStateWithoutWeakeningRequiredChecks() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of()));
        String readPermission = PermissionCodes.DataModel.fieldReadPermissionCode("customer_profile", "tax_identifier");
        String writePermission = PermissionCodes.DataModel.fieldWritePermissionCode("customer_profile", "tax_identifier");
        when(jdbc.queryForObject(anyString(), eq(Integer.class),
                eq("alice"), eq(readPermission))).thenReturn(1);
        when(jdbc.queryForObject(anyString(), eq(Integer.class),
                eq("alice"), eq(writePermission))).thenReturn(0);

        assertTrue(service.hasCurrentUserPermission(readPermission));
        assertFalse(service.hasCurrentUserPermission(writePermission));
    }

    @Test
    void fieldPermissionLookupReturnsFalseWithoutAuthenticatedPrincipal() {
        assertFalse(service.hasCurrentUserPermission("data.customer_profile.field.tax_identifier_ab12cd34.read"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void modelScopedPermissionUsesCanonicalV99CodeAndDatabaseGrant() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of()));
        when(jdbc.queryForObject(anyString(), eq(Integer.class),
                eq("alice"), eq("data.invoice_record.update"))).thenReturn(1);

        assertDoesNotThrow(() -> service.requireDataModelPermission(
                "invoice_record", PermissionCodes.DataModel.Action.UPDATE));

        verify(jdbc).queryForObject(anyString(), eq(Integer.class),
                eq("alice"), eq("data.invoice_record.update"));
    }

    @Test
    void modelScopedPermissionRejectsInvalidModelCodeBeforeDatabaseLookup() {
        assertThrows(IllegalArgumentException.class, () -> service.requireDataModelPermission(
                "invoice_record; DROP TABLE duno_user", PermissionCodes.DataModel.Action.READ));
        assertThrows(IllegalArgumentException.class, () -> service.requireDataModelPermission(
                "a", PermissionCodes.DataModel.Action.READ));
        assertThrows(IllegalArgumentException.class, () -> service.requireDataModelPermission(
                "invoice_record", null));
        verifyNoInteractions(jdbc);
    }

    @Test
    void modelPermissionCodeMatchesMigrationV99ActionNames() {
        assertEquals("data.invoice_record.read", PermissionCodes.DataModel.permissionCode(
                "invoice_record", PermissionCodes.DataModel.Action.READ));
        assertEquals("data.invoice_record.create", PermissionCodes.DataModel.permissionCode(
                "invoice_record", PermissionCodes.DataModel.Action.CREATE));
        assertEquals("data.invoice_record.update", PermissionCodes.DataModel.permissionCode(
                "invoice_record", PermissionCodes.DataModel.Action.UPDATE));
    }
}
