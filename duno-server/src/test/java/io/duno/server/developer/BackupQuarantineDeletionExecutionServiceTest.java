package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BackupQuarantineDeletionExecutionServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    private BackupQuarantineDeletionExecutionService service() {
        return new BackupQuarantineDeletionExecutionService(jdbc, authorization, "/tmp/duno",
                Duration.ofHours(24), Duration.ofHours(2), transactions);
    }

    @Test
    void executionRequiresManagePermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        assertThrows(IdentityAccessDeniedException.class, () -> service().execute(1));
        verifyNoInteractions(jdbc, transactions);
    }

    @Test
    void rejectsInvalidRequestIdBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service().execute(0));
        verifyNoInteractions(jdbc, transactions);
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
    void refusesExecutionWhenStorageIsNotConfigured() {
        BackupQuarantineDeletionExecutionService invalid =
                new BackupQuarantineDeletionExecutionService(jdbc, authorization, "",
                        Duration.ofHours(24), Duration.ofHours(2), transactions);
        assertThrows(IllegalStateException.class, () -> invalid.execute(1));
        verifyNoInteractions(jdbc, transactions);
    }

    @Test
    void refusesInvalidIntegrityEvidenceAge() {
        BackupQuarantineDeletionExecutionService invalid =
                new BackupQuarantineDeletionExecutionService(jdbc, authorization, "/tmp/duno",
                        Duration.ofDays(2), Duration.ofHours(2), transactions);
        assertThrows(IllegalStateException.class, () -> invalid.execute(1));
        verifyNoInteractions(jdbc, transactions);
    }
    @Test
    void executionHistoryExposesEvaluationProvenance() {
        BackupQuarantineDeletionExecutionService.Execution execution =
                new BackupQuarantineDeletionExecutionService.Execution(1, 2, 3, 4, 44L,
                        "SUCCEEDED", "a".repeat(64), 10, Instant.EPOCH, Instant.EPOCH,
                        Instant.EPOCH.plusSeconds(1), 5, null);
        assertEquals(44L, execution.evaluationId());
    }

    @Test
    void staleTimeoutIncludesFiveMinuteGracePeriod() {
        assertEquals(Duration.ofHours(2).plusMinutes(5).toMillis(),
                BackupQuarantineDeletionExecutionService.staleAfterMillis(Duration.ofHours(2)));
    }

    @Test
    void rejectsNonPositiveOrOverflowingReconciliationTimeout() {
        assertThrows(IllegalStateException.class,
                () -> BackupQuarantineDeletionExecutionService.staleAfterMillis(Duration.ZERO));
        assertThrows(IllegalStateException.class,
                () -> BackupQuarantineDeletionExecutionService.staleAfterMillis(Duration.ofSeconds(Long.MAX_VALUE)));
    }

}
