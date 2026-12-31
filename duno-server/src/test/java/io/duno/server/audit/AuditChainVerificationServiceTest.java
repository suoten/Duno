package io.duno.server.audit;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class AuditChainVerificationServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final AuditChainVerificationService service = new AuditChainVerificationService(jdbc, authorization, dataScopes);

    @BeforeEach
    void grantAllScopeForChainVerificationTests() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, true, false, false));
    }

    @Test
    void requiresAllDataScopeBeforeVerifyingTheGlobalChain() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, true, false));
        assertThrows(IdentityAccessDeniedException.class, service::verify);
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Audit.CHAIN_VERIFY);
        verifyNoInteractions(jdbc);
    }

    @Test
    void requiresDedicatedChainVerificationPermissionBeforeQuerying() {
        doThrow(new IdentityAccessDeniedException("denied"))
                .when(authorization).requireCurrentUserPermission(PermissionCodes.Audit.CHAIN_VERIFY);
        assertThrows(IdentityAccessDeniedException.class, service::verify);
        verifyNoInteractions(jdbc);
    }

    @Test
    void acceptsEmptyChain() {
        when(jdbc.queryForList(anyString())).thenReturn(List.of());
        var result = service.verify();
        assertTrue(result.valid());
        assertEquals(0, result.checkedEvents());
        assertNull(result.firstInvalidPosition());
    }

    @Test
    void reportsFirstBrokenLink() {
        when(jdbc.queryForList(anyString())).thenReturn(List.of(
                Map.of("chain_position", 1L, "previous_hash", "0".repeat(64),
                        "event_hash", "a".repeat(64), "calculated_hash", "a".repeat(64)),
                Map.of("chain_position", 2L, "previous_hash", "b".repeat(64),
                        "event_hash", "c".repeat(64), "calculated_hash", "c".repeat(64))
        ));
        var result = service.verify();
        assertFalse(result.valid());
        assertEquals(2L, result.firstInvalidPosition());
        assertEquals("PREVIOUS_HASH_MISMATCH", result.failureCode());
        assertEquals(2, result.checkedEvents());
    }

    @Test
    void reportsEventDigestMismatch() {
        when(jdbc.queryForList(anyString())).thenReturn(List.of(
                Map.of("chain_position", 1L, "previous_hash", "0".repeat(64),
                        "event_hash", "a".repeat(64), "calculated_hash", "b".repeat(64))
        ));
        var result = service.verify();
        assertFalse(result.valid());
        assertEquals("EVENT_HASH_MISMATCH", result.failureCode());
    }
}
