package io.duno.server.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RolePermissionManagementServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final RolePermissionManagementService service =
            new RolePermissionManagementService(jdbc, authorization);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("security-operator", "n/a", List.of()));
    }

    private void stubLookups() {
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("security-operator"))).thenReturn(7L);
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("operator"))).thenReturn(20L);
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("ticket.read"))).thenReturn(30L);
    }

    @Test
    void grantUsesAuthenticatedActorAndWritesAuditInSameServiceTransaction() {
        authenticate();
        stubLookups();
        when(jdbc.update(anyString(), eq(20L), eq(30L), eq(7L))).thenReturn(1);
        when(jdbc.update(anyString(), eq("ROLE_PERMISSION_GRANTED"), eq(7L), eq("operator"), eq("ticket.read"))).thenReturn(1);

        assertTrue(service.grant("operator", "ticket.read"));

        verify(authorization).requireCurrentUserPermission(PermissionCodes.Security.PERMISSION_MANAGE);
        verify(jdbc).update(anyString(), eq("ROLE_PERMISSION_GRANTED"), eq(7L), eq("operator"), eq("ticket.read"));
    }

    @Test
    void duplicateGrantIsIdempotentAndDoesNotCreateMisleadingAuditEvent() {
        authenticate();
        stubLookups();
        when(jdbc.update(anyString(), eq(20L), eq(30L), eq(7L))).thenReturn(0);

        assertFalse(service.grant("operator", "ticket.read"));
        verify(jdbc, never()).update(anyString(), eq("ROLE_PERMISSION_GRANTED"), eq(7L), anyString(), anyString());
    }

    @Test
    void refusesPrivilegedRoleMutation() {
        authenticate();
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("security-operator"))).thenReturn(7L);
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("sys_admin")))
                .thenThrow(new EmptyResultDataAccessException(1));

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.grant("sys_admin", "ticket.read"));
        verify(jdbc, never()).update(anyString(), anyString(), anyString());
    }

    @Test
    void rejectsMissingAuthenticationAndBlankIdentifiers() {
        assertThrows(IdentityAccessDeniedException.class,
                () -> service.grant("operator", "ticket.read"));
        authenticate();
        assertThrows(IllegalArgumentException.class, () -> service.grant(" ", "ticket.read"));
        assertThrows(IllegalArgumentException.class, () -> service.revoke("operator", null));
    }


    @Test
    void disabledOrdinaryRoleCannotReceiveNewPermissions() {
        authenticate();
        stubLookups();
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("operator")))
                .thenThrow(new EmptyResultDataAccessException(1));

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.grant("operator", "ticket.read"));

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(sql.capture(), eq(Long.class), eq("operator"));
        org.junit.jupiter.api.Assertions.assertTrue(sql.getValue().contains("status = 'ACTIVE'"));
        verify(jdbc, never()).update(anyString(), eq(20L), eq(30L), eq(7L));
    }

    @Test
    void revokeIsAuditedOnlyWhenGrantActuallyExisted() {
        authenticate();
        stubLookups();
        when(jdbc.update(anyString(), eq(20L), eq(30L))).thenReturn(1);
        when(jdbc.update(anyString(), eq("ROLE_PERMISSION_REVOKED"), eq(7L), eq("operator"), eq("ticket.read"))).thenReturn(1);

        assertDoesNotThrow(() -> service.revoke("operator", "ticket.read"));
        verify(jdbc).update(anyString(), eq("ROLE_PERMISSION_REVOKED"), eq(7L), eq("operator"), eq("ticket.read"));
    }
}
