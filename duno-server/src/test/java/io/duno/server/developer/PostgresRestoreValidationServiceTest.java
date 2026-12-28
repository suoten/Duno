package io.duno.server.developer;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PostgresRestoreValidationServiceTest {
    @Test void requiresExactFlywayMigrationVersionMatch() {
        assertTrue(PostgresRestoreValidationService.sameMigrationVersion("33", "33"));
        assertFalse(PostgresRestoreValidationService.sameMigrationVersion("32", "33"));
        assertFalse(PostgresRestoreValidationService.sameMigrationVersion("33", null));
        assertFalse(PostgresRestoreValidationService.sameMigrationVersion(null, "33"));
        assertFalse(PostgresRestoreValidationService.sameMigrationVersion("", ""));
    }

    @Test void failedVerificationHasNoVerifiedSchemaClaims() {
        var result = PostgresRestoreValidationService.VerificationResult.failed("schema mismatch");
        assertEquals("FAILED", result.status());
        assertEquals(0, result.verifiedTableCount());
        assertNull(result.migrationVersion());
        assertEquals("schema mismatch", result.detail());
    }
}
