package io.duno.server.developer;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.*;

class PostgresRestoreExecutionServiceTest {
    @Test void acceptsOnlyDedicatedRestoreDatabaseNames() {
        assertDoesNotThrow(() -> PostgresRestoreExecutionService.validateTargetDatabase("duno_restore_ci"));
        assertDoesNotThrow(() -> PostgresRestoreExecutionService.validateTargetDatabase("duno_restore_test_01"));
    }
    @Test void rejectsProductionOrMalformedDatabaseNames() {
        for (String name : new String[] {"duno", "production", "duno_restore_", "duno_restore_prod-main", "duno_restore_x;drop"})
            assertThrows(IllegalArgumentException.class, () -> PostgresRestoreExecutionService.validateTargetDatabase(name));
    }

    @Test void requiresRestoreCredentialsToDifferFromApplicationCredentials() {
        assertDoesNotThrow(() -> PostgresRestoreExecutionService.validateCredentialSeparation(
                "duno_restore", "restore-secret", "duno_app", "application-secret"));
    }

    @Test void rejectsReusingApplicationUsernameOrPassword() {
        assertThrows(IllegalStateException.class, () -> PostgresRestoreExecutionService.validateCredentialSeparation(
                "duno_app", "restore-secret", "duno_app", "application-secret"));
        assertThrows(IllegalStateException.class, () -> PostgresRestoreExecutionService.validateCredentialSeparation(
                "duno_restore", "application-secret", "duno_app", "application-secret"));
    }

    @Test void rejectsMissingRestoreOrApplicationCredentials() {
        assertThrows(IllegalStateException.class, () -> PostgresRestoreExecutionService.validateCredentialSeparation(
                "", "restore-secret", "duno_app", "application-secret"));
        assertThrows(IllegalStateException.class, () -> PostgresRestoreExecutionService.validateCredentialSeparation(
                "duno_restore", "restore-secret", "duno_app", ""));
    }
    @Test void restoreReconciliationGracePeriodRequiresPositiveTimeout() {
        assertEquals(Duration.ofMinutes(125).toMillis(),
                PostgresRestoreExecutionService.staleAfterMillis(Duration.ofMinutes(120)));
        assertThrows(IllegalStateException.class,
                () -> PostgresRestoreExecutionService.staleAfterMillis(Duration.ZERO));
        assertThrows(IllegalStateException.class,
                () -> PostgresRestoreExecutionService.staleAfterMillis(Duration.ofSeconds(-1)));
        assertThrows(IllegalStateException.class,
                () -> PostgresRestoreExecutionService.staleAfterMillis(Duration.ofSeconds(Long.MAX_VALUE)));
    }

    @Test void mapsOnlyTerminalExecutionStatesToTerminalProgressStages() {
        assertEquals("COMPLETED", PostgresRestoreExecutionService.terminalStage("SUCCEEDED"));
        assertEquals("FAILED", PostgresRestoreExecutionService.terminalStage("FAILED"));
        assertThrows(IllegalArgumentException.class,
                () -> PostgresRestoreExecutionService.terminalStage("RUNNING"));
    }

    @Test void assignsStablePostgresApplicationNamesToRestoreExecutions() {
        assertEquals("duno-restore-1", PostgresRestoreExecutionService.restoreApplicationName(1));
        assertEquals("duno-restore-987654", PostgresRestoreExecutionService.restoreApplicationName(987654));
        assertThrows(IllegalArgumentException.class,
                () -> PostgresRestoreExecutionService.restoreApplicationName(0));
    }

}
