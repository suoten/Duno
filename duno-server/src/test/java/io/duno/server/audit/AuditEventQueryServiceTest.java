package io.duno.server.audit;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;

import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class AuditEventQueryServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final AuditEventQueryService service = new AuditEventQueryService(jdbc, authorization, dataScopes);

    @BeforeEach
    void grantAllScopeForExistingAuditTests() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, true, false, false));
    }

    @Test void requiresAuditReadPermissionBeforeQueryingEvents() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Audit.EVENT_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service.search(null, null, null, null, null, 0, 20));
        verifyNoInteractions(jdbc);
    }

    @Test void requiresAuditReadPermissionBeforeReturningIdentityEnrichedEvents() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Audit.EVENT_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service.search("LOGIN", "alice", "bob", null, null, 0, 20));
        verifyNoInteractions(jdbc);
    }

    @Test void rejectsNegativePageAndDoesNotQueryDatabase() {
        assertThrows(IllegalArgumentException.class, () -> service.search(null, null, null, null, null, -1, 20));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Audit.EVENT_READ);
        verifyNoInteractions(jdbc);
    }

    @Test void rejectsUnboundedPageSizes() {
        assertThrows(IllegalArgumentException.class, () -> service.search(null, null, null, null, null, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> service.search(null, null, null, null, null, 0, 101));
        verifyNoInteractions(jdbc);
    }

    @Test void rejectsOverlongEventTypeFilter() {
        assertThrows(IllegalArgumentException.class, () -> service.search("x".repeat(81), null, null, null, null, 0, 20));
        verifyNoInteractions(jdbc);
    }

    @Test void rejectsOverlongActorUsernameFilter() {
        assertThrows(IllegalArgumentException.class, () -> service.search(null, "x".repeat(65), null, null, null, 0, 20));
        verifyNoInteractions(jdbc);
    }

    @Test void rejectsOverlongSubjectUsernameFilter() {
        assertThrows(IllegalArgumentException.class, () -> service.search(null, null, "x".repeat(65), null, null, 0, 20));
        verifyNoInteractions(jdbc);
    }

    @Test void rejectsInvertedDateRangeBeforeQueryingDatabase() {
        Instant from = Instant.parse("2026-12-28T12:00:00Z");
        Instant to = Instant.parse("2026-12-28T11:59:59Z");
        assertThrows(IllegalArgumentException.class, () -> service.search(null, null, null, from, to, 0, 20));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Audit.EVENT_READ);
        verifyNoInteractions(jdbc);
    }
}
