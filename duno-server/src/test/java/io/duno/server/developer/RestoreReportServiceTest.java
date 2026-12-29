package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestoreReportServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final RestoreReportService service = new RestoreReportService(jdbc, authorization);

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
        assertEquals("BACKUP_SNAPSHOT_MISMATCH", diagnosis.category());
        assertTrue(diagnosis.recommendedAction().contains("隔离恢复"));
        assertFalse(diagnosis.recommendedAction().contains("password"));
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
}
