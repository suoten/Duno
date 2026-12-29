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

    @Test void requiresRelationshipTablesUsedByIntegrityChecks() {
        assertTrue(PostgresRestoreValidationService.REQUIRED_TABLES.containsAll(java.util.List.of(
                "duno_user_role", "duno_role_permission", "duno_user_position",
                "duno_backup_verification", "duno_backup_archive_inspection",
                "duno_restore_rehearsal")));
        assertEquals(14, PostgresRestoreValidationService.REQUIRED_TABLES.size());
    }

    @Test void businessIntegrityChecksExposeNamedCategories() {
        assertEquals(12, PostgresRestoreValidationService.BUSINESS_INTEGRITY_CHECKS.size());
        assertTrue(PostgresRestoreValidationService.BUSINESS_INTEGRITY_CHECKS.stream()
                .anyMatch(check -> check.name().equals("role_permission_grants")));
        assertTrue(PostgresRestoreValidationService.BUSINESS_INTEGRITY_CHECKS.stream()
                .anyMatch(check -> check.name().equals("operator_rehearsal_owners")));
    }

    @Test void integrityCheckNamesAreStableForStructuredEvidence() {
        assertEquals(PostgresRestoreValidationService.BUSINESS_INTEGRITY_CHECKS.size(),
                PostgresRestoreValidationService.BUSINESS_INTEGRITY_CHECKS.stream()
                        .map(PostgresRestoreValidationService.IntegrityCheck::name).distinct().count());
        assertTrue(PostgresRestoreValidationService.BUSINESS_INTEGRITY_CHECKS.stream()
                .allMatch(check -> check.name().matches("[a-z_]+")));
    }
    @Test void failedVerificationHasNoVerifiedSchemaClaims() {
        var result = PostgresRestoreValidationService.VerificationResult.failed("schema mismatch");
        assertEquals("FAILED", result.status());
        assertEquals(0, result.verifiedTableCount());
        assertNull(result.migrationVersion());
        assertEquals("schema mismatch", result.detail());
        assertEquals("[]", result.checksJson());
    }
}
