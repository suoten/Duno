package io.duno.server.audit;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class AuditEventQueryServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final AuditEventQueryService service = new AuditEventQueryService(jdbc, authorization);

    @Test void requiresAuditReadPermissionBeforeQueryingEvents() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Audit.EVENT_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service.search(null, null, null, 0, 20));
        verifyNoInteractions(jdbc);
    }

    @Test void requiresAuditReadPermissionBeforeReturningIdentityEnrichedEvents() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Audit.EVENT_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service.search("LOGIN", "alice", "bob", 0, 20));
        verifyNoInteractions(jdbc);
    }

    @Test void rejectsNegativePageAndDoesNotQueryDatabase() {
        assertThrows(IllegalArgumentException.class, () -> service.search(null, null, null, -1, 20));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Audit.EVENT_READ);
        verifyNoInteractions(jdbc);
    }

    @Test void rejectsUnboundedPageSizes() {
        assertThrows(IllegalArgumentException.class, () -> service.search(null, null, null, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> service.search(null, null, null, 0, 101));
        verifyNoInteractions(jdbc);
    }

    @Test void rejectsOverlongEventTypeFilter() {
        assertThrows(IllegalArgumentException.class, () -> service.search("x".repeat(81), null, null, 0, 20));
        verifyNoInteractions(jdbc);
    }

    @Test void rejectsOverlongActorUsernameFilter() {
        assertThrows(IllegalArgumentException.class, () -> service.search(null, "x".repeat(65), null, 0, 20));
        verifyNoInteractions(jdbc);
    }

    @Test void rejectsOverlongSubjectUsernameFilter() {
        assertThrows(IllegalArgumentException.class, () -> service.search(null, null, "x".repeat(65), 0, 20));
        verifyNoInteractions(jdbc);
    }
}
