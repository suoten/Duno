package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestoreReportServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final RestoreReportService service = new RestoreReportService(jdbc, authorization, dataScopes);

    @Test
    void restoreExecutionReportSqlKeepsHeartbeatAndVerificationColumnsSeparated() {
        String sql = RestoreReportService.restoreExecutionsSql();
        assertTrue(sql.contains("AS heartbeat_age_ms,"));
        assertTrue(sql.contains("verification_status, verification_completed_at"));
        assertTrue(sql.contains("ELSE NULL END AS heartbeat_age_ms"));
        assertTrue(sql.contains("verification_checks::text AS verification_checks"));
    }

    @Test
    void reportRequiresReadPermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service.report(1, 20));
        verifyNoInteractions(jdbc);
    }

    @Test
    void reportRejectsInvalidArtifactAndLimit() {
        assertThrows(IllegalArgumentException.class, () -> service.report(0, 20));
        assertThrows(IllegalArgumentException.class, () -> service.report(1, 0));
        assertThrows(IllegalArgumentException.class, () -> service.report(1, 51));
        verifyNoInteractions(jdbc);
    }

    @Test
    void failureDiagnosisUsesStructuredVerificationEvidenceAndSafeActions() throws Exception {
        var checks = new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                [{"name":"business_snapshot_table_comparison","status":"FAILED",
                  "detail":"content hash mismatch"}]
                """);
        var diagnosis = RestoreReportService.failureDiagnosis("FAILED", "VERIFYING", "FAILED", checks);
        assertEquals("BACKUP_SNAPSHOT_TABLE_MISMATCH", diagnosis.category());
        assertTrue(diagnosis.recommendedAction().contains("隔离恢复"));
        assertFalse(diagnosis.recommendedAction().contains("password"));
    }

    @Test
    void snapshotDiagnosisIdentifiesAffectedTableAndMismatchKind() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var contentMismatch = RestoreReportService.failureDiagnosis("FAILED", "VERIFYING", "FAILED",
                mapper.readTree("""
                        [{"name":"business_snapshot_table_comparison","status":"FAILED",
                          "table":"duno_user_notification","rowCountMatches":true,"sha256Matches":false}]
                        """));
        assertEquals("BACKUP_SNAPSHOT_TABLE_MISMATCH", contentMismatch.category());
        assertEquals("duno_user_notification", contentMismatch.affectedTable());
        assertEquals("CONTENT_HASH", contentMismatch.mismatchType());

        var rowCountMismatch = RestoreReportService.failureDiagnosis("FAILED", "VERIFYING", "FAILED",
                mapper.readTree("""
                        [{"name":"business_snapshot_table_comparison","status":"FAILED",
                          "table":"duno_user","rowCountMatches":false,"sha256Matches":true}]
                        """));
        assertEquals("ROW_COUNT", rowCountMismatch.mismatchType());

        var combinedMismatch = RestoreReportService.failureDiagnosis("FAILED", "VERIFYING", "FAILED",
                mapper.readTree("""
                        [{"name":"business_snapshot_table_comparison","status":"FAILED",
                          "table":"duno_role","rowCountMatches":false,"sha256Matches":false}]
                        """));
        assertEquals("ROW_COUNT_AND_CONTENT", combinedMismatch.mismatchType());
    }

    @Test
    void snapshotDiagnosisDistinguishesMissingTableBaselineFromMissingDigest() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var missingTable = RestoreReportService.failureDiagnosis("FAILED", "VERIFYING", "FAILED",
                mapper.readTree("""
                        [{"name":"business_snapshot_duno_user_notification","status":"FAILED"}]
                        """));
        assertEquals("BACKUP_SNAPSHOT_BASELINE_MISSING", missingTable.category());
        assertEquals("duno_user_notification", missingTable.affectedTable());
        assertEquals("BASELINE_MISSING", missingTable.mismatchType());

        var missingDigest = RestoreReportService.failureDiagnosis("FAILED", "VERIFYING", "FAILED",
                mapper.readTree("""
                        [{"name":"business_snapshot_content_comparison","status":"FAILED"}]
                        """));
        assertEquals("BACKUP_SNAPSHOT_DIGEST_MISSING", missingDigest.category());
        assertNull(missingDigest.affectedTable());
    }

    @Test
    void failureDiagnosisCoversMigrationSchemaConstraintsAndAuditEvidence() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var migration = RestoreReportService.failureDiagnosis("FAILED", "VERIFYING", "FAILED",
                mapper.readTree("[{\"name\":\"migration_version\",\"status\":\"FAILED\"}]"));
        assertEquals("MIGRATION_VERSION_MISMATCH", migration.category());
        var tables = RestoreReportService.failureDiagnosis("FAILED", "VERIFYING", "FAILED",
                mapper.readTree("[{\"name\":\"required_tables\",\"status\":\"FAILED\"}]"));
        assertEquals("REQUIRED_TABLE_MISSING", tables.category());
        var operationalTables = RestoreReportService.failureDiagnosis("FAILED", "VERIFYING", "FAILED",
                mapper.readTree("[{\"name\":\"required_operational_tables\",\"status\":\"FAILED\"}]"));
        assertEquals("OPERATIONAL_TABLE_MISSING", operationalTables.category());
        var foreignKeys = RestoreReportService.failureDiagnosis("FAILED", "VERIFYING", "FAILED",
                mapper.readTree("[{\"name\":\"validated_foreign_keys\",\"status\":\"FAILED\"}]"));
        assertEquals("FOREIGN_KEY_VALIDATION_FAILED", foreignKeys.category());
        var audit = RestoreReportService.failureDiagnosis("FAILED", "VERIFYING", "FAILED",
                mapper.readTree("[{\"name\":\"audit_hash_chain\",\"status\":\"FAILED\"}]"));
        assertEquals("AUDIT_CHAIN_INTEGRITY_FAILED", audit.category());
    }

    @Test
    void failureDiagnosisDistinguishesRestoreToolFailuresFromValidationFailures() {
        var restore = RestoreReportService.failureDiagnosis("FAILED", "RESTORING", "NOT_RUN",
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode());
        assertEquals("PG_RESTORE_FAILED", restore.category());
        assertTrue(restore.recommendedAction().contains("磁盘空间"));

        var success = RestoreReportService.failureDiagnosis("SUCCEEDED", "COMPLETED", "PASSED",
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode());
        assertNull(success);
    }
    @Test
    void failureDiagnosisRecognizesBackupOperationalIntegrityChecks() throws Exception {
        var checks = new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                [{"name":"user_notification_references","status":"FAILED"}]
                """);
        var diagnosis = RestoreReportService.failureDiagnosis("FAILED", "VERIFYING", "FAILED", checks);
        assertEquals("BUSINESS_INTEGRITY_FAILED", diagnosis.category());
    }

    @Test
    void failureDiagnosisRecognizesNamedBusinessRelationshipChecks() throws Exception {
        var checks = new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                [{"name":"user_role_assignments","status":"FAILED"}]
                """);
        var diagnosis = RestoreReportService.failureDiagnosis("FAILED", "VERIFYING", "FAILED", checks);
        assertEquals("BUSINESS_INTEGRITY_FAILED", diagnosis.category());
        assertTrue(diagnosis.recommendedAction().contains("不要直接删除孤立记录"));
    }

}
