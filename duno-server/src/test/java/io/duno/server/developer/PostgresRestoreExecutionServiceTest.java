package io.duno.server.developer;

import org.junit.jupiter.api.Test;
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
}