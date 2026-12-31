package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BackupQuarantineDeletionApprovalServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final BackupQuarantineService quarantine = mock(BackupQuarantineService.class);

    private BackupQuarantineDeletionApprovalService service() {
        return new BackupQuarantineDeletionApprovalService(jdbc, authorization, dataScopes, quarantine,
                Duration.ofDays(30), Duration.ofDays(7), Duration.ofHours(24));
    }

    @Test
    void requestRequiresManagePermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        assertThrows(IdentityAccessDeniedException.class, () -> service().request(1));
        verifyNoInteractions(jdbc, quarantine);
    }

    @Test
    void rejectsInvalidRequestIdBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service().request(0));
        verifyNoInteractions(jdbc, quarantine);
    }

    @Test
    void listingRequiresReadPermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service().list(20));
        verifyNoInteractions(jdbc);
    }

    @Test
    void listingLimitIsBounded() {
        assertThrows(IllegalArgumentException.class, () -> service().list(201));
        verifyNoInteractions(jdbc);
    }

    @Test
    void deletionRequestExposesEvaluationProvenance() {
        BackupQuarantineDeletionApprovalService.DeletionRequest request =
                new BackupQuarantineDeletionApprovalService.DeletionRequest(1, 2, 3, 44L, 5,
                        Instant.EPOCH, Instant.EPOCH.plusSeconds(1), "PENDING", null, null, null, null, null, null);
        assertEquals(44L, request.evaluationId());
        assertNull(request.executedAt());
        assertNull(request.executedExecutionId());

        var completed = new BackupQuarantineDeletionApprovalService.DeletionRequest(
                2, 3, 4, 45L, 6, Instant.EPOCH, Instant.EPOCH.plusSeconds(1),
                "EXECUTED", 7L, Instant.EPOCH.plusSeconds(2), null, null,
                Instant.EPOCH.plusSeconds(3), 88L);
        assertEquals("EXECUTED", completed.status());
        assertEquals(88L, completed.executedExecutionId());
        assertEquals(Instant.EPOCH.plusSeconds(3), completed.executedAt());
    }

    @Test
    void rejectsUnsafeCoolingPeriodConfigurationBeforeDatabaseAccess() {
        BackupQuarantineDeletionApprovalService invalid =
                new BackupQuarantineDeletionApprovalService(jdbc, authorization, dataScopes, quarantine,
                        Duration.ofDays(29), Duration.ofDays(7), Duration.ofHours(24));
        assertThrows(IllegalStateException.class, () -> invalid.request(1));
        verifyNoInteractions(jdbc, quarantine);
    }
}
