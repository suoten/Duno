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

    @Test void requiresOperationalAlertAndNotificationTablesWithoutChangingSnapshotBaseline() {
        assertEquals(14, PostgresRestoreValidationService.REQUIRED_TABLES.size());
        assertEquals(4, PostgresRestoreValidationService.REQUIRED_OPERATIONAL_TABLES.size());
        assertEquals(18, PostgresRestoreValidationService.SNAPSHOT_TABLES.size());
        assertTrue(PostgresRestoreValidationService.SNAPSHOT_TABLES.containsAll(
                PostgresRestoreValidationService.REQUIRED_OPERATIONAL_TABLES));
        assertTrue(PostgresRestoreValidationService.REQUIRED_OPERATIONAL_TABLES.containsAll(java.util.List.of(
                "duno_backup_operational_alert", "duno_backup_operational_alert_action",
                "duno_backup_operational_alert_escalation", "duno_user_notification")));
    }

    @Test void operationalIntegrityChecksCoverAlertOwnershipAuditEscalationAndNotifications() {
        assertEquals(4, PostgresRestoreValidationService.OPERATIONAL_INTEGRITY_CHECKS.size());
        assertTrue(PostgresRestoreValidationService.OPERATIONAL_INTEGRITY_CHECKS.stream()
                .anyMatch(check -> check.name().equals("backup_alert_action_references")));
        assertTrue(PostgresRestoreValidationService.OPERATIONAL_INTEGRITY_CHECKS.stream()
                .anyMatch(check -> check.name().equals("user_notification_references")));
        assertTrue(PostgresRestoreValidationService.OPERATIONAL_INTEGRITY_CHECKS.stream()
                .allMatch(check -> check.name().matches("[a-z_]+")));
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

    @Test void perTableComparisonEvidenceCarriesBothDigestsAndCounts() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var evidence = mapper.readTree(PostgresRestoreValidationService.tableComparison(
                "duno_user", 12, 12, "a".repeat(64), "a".repeat(64), true, true, 2));
        assertEquals("duno_user", evidence.path("table").asText());
        assertEquals(12, evidence.path("baselineRowCount").asLong());
        assertEquals(12, evidence.path("restoredRowCount").asLong());
        assertTrue(evidence.path("rowCountMatches").asBoolean());
        assertEquals("a".repeat(64), evidence.path("baselineSha256").asText());
        assertEquals("a".repeat(64), evidence.path("restoredSha256").asText());
        assertTrue(evidence.path("sha256Matches").asBoolean());
        assertEquals("PASSED", evidence.path("status").asText());
    }

    @Test void versionThreeComparisonEvidenceCoversOperationalTables() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var evidence = mapper.readTree(PostgresRestoreValidationService.tableComparison(
                "duno_user_notification", 7, 7, "c".repeat(64), "c".repeat(64), true, true, 3));
        assertEquals("duno_user_notification", evidence.path("table").asText());
        assertEquals("PASSED", evidence.path("status").asText());
        assertTrue(evidence.path("sha256Matches").asBoolean());
        assertTrue(evidence.path("detail").asText().contains("SHA-256"));
    }

    @Test void perTableComparisonEvidenceExplainsContentMismatchAndLegacyBaseline() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var mismatch = mapper.readTree(PostgresRestoreValidationService.tableComparison(
                "duno_role", 4, 4, "a".repeat(64), "b".repeat(64), true, false, 2));
        assertEquals("FAILED", mismatch.path("status").asText());
        assertFalse(mismatch.path("sha256Matches").asBoolean());
        var legacy = mapper.readTree(PostgresRestoreValidationService.tableComparison(
                "duno_permission", 4, 4, null, "b".repeat(64), true, null, 1));
        assertTrue(legacy.path("baselineSha256").isNull());
        assertTrue(legacy.path("sha256Matches").isNull());
        assertTrue(legacy.path("detail").asText().contains("旧版基线"));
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
