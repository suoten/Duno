package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackupRetentionServiceTest {
    @TempDir Path storageRoot;
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private BackupRetentionService service() { return new BackupRetentionService(jdbc, authorization, dataScopes, storageRoot.toString()); }

    @Test
    void requiresReadPermissionBeforeQueryingRetentionEvidence() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);

        assertThrows(IdentityAccessDeniedException.class, () -> service().preview(30, 3, 100));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsOutOfRangeRetentionParametersBeforeQuerying() {
        assertThrows(IllegalArgumentException.class, () -> service().preview(0, 3, 100));
        assertThrows(IllegalArgumentException.class, () -> service().preview(3651, 3, 100));
        assertThrows(IllegalArgumentException.class, () -> service().preview(30, 0, 100));
        assertThrows(IllegalArgumentException.class, () -> service().preview(30, 101, 100));
        assertThrows(IllegalArgumentException.class, () -> service().preview(30, 3, 201));
        verifyNoInteractions(jdbc);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void returnsOnlyDatabaseClassifiedPreviewCandidatesAndKeepsPolicyVisible() throws Exception {
        byte[] content = "verified backup bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(storageRoot.resolve("backup.dump"), content);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        var candidate = new BackupRetentionService.RetentionCandidate(7, "local://backup.dump",
                hash, content.length, "FULL", "ATTESTED", Instant.EPOCH, 4,
                "MATCH", "ARCHIVE_VALID", 0, "ELIGIBLE_PREVIEW_ONLY", true);
        when(dataScopes.currentUserScope()).thenReturn(new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        doReturn(List.of()).when(jdbc).query(anyString(), any(RowMapper.class), any(Object[].class));
        doReturn(List.of(candidate)).when(jdbc).query(contains("restore_execution_count"), any(RowMapper.class), any(Object[].class));
        when(jdbc.queryForObject(contains("SELECT COUNT(*)"), eq(Long.class), any(Object[].class))).thenReturn(245L);
        when(jdbc.query(contains("GROUP BY retention_reason"), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(new BackupRetentionService.RetentionReasonCount(
                        "ELIGIBLE_PREVIEW_ONLY", 8, 8_000L)));

        var plan = service().preview(30, 3, 100);

        assertEquals(30, plan.minimumAgeDays());
        assertEquals(3, plan.retainLatestPerKind());
        assertEquals(245, plan.totalArtifacts());
        assertEquals(1, plan.returnedArtifacts());
        assertEquals(1, plan.eligibleCandidateCount());
        assertEquals(8, plan.databaseEligibleCandidateCount());
        assertEquals(8_000L, plan.databaseEligibleBytes());
        assertEquals("ELIGIBLE_PREVIEW_ONLY", plan.reasonBreakdown().get(0).reason());
        assertTrue(plan.candidates().get(0).eligible());
        verify(jdbc).queryForObject(contains("SELECT COUNT(*)"), eq(Long.class), any(Object[].class));
        verify(jdbc, atLeastOnce()).query(contains("duno_backup_verification"), any(RowMapper.class), any(Object[].class));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void changedFileIsNeverPresentedAsEligibleEvenWhenLatestDatabaseVerificationMatched() throws Exception {
        Files.writeString(storageRoot.resolve("backup.dump"), "changed after verification");
        var candidate = new BackupRetentionService.RetentionCandidate(8, "local://backup.dump",
                "a".repeat(64), 1024, "FULL", "ATTESTED", Instant.EPOCH, 4,
                "MATCH", "ARCHIVE_VALID", 0, "ELIGIBLE_PREVIEW_ONLY", true);
        when(dataScopes.currentUserScope()).thenReturn(new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        doReturn(List.of(candidate)).when(jdbc).query(contains("FROM duno_backup_artifact a"), any(RowMapper.class), any(Object[].class));
        when(jdbc.queryForObject(contains("SELECT COUNT(*)"), eq(Long.class), any(Object[].class))).thenReturn(1L);
        when(jdbc.query(contains("GROUP BY retention_reason"), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());
        var plan = service().preview(30, 3, 100);
        assertFalse(plan.candidates().get(0).eligible());
        assertEquals("FILE_CONTENT_MISMATCH", plan.candidates().get(0).reason());
        assertEquals(0, plan.eligibleCandidateCount());
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void missingFileIsNeverPresentedAsEligible() {
        when(dataScopes.currentUserScope()).thenReturn(new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        var candidate = new BackupRetentionService.RetentionCandidate(9, "local://missing.dump",
                "a".repeat(64), 1024, "FULL", "ATTESTED", Instant.EPOCH, 4,
                "MATCH", "ARCHIVE_VALID", 0, "ELIGIBLE_PREVIEW_ONLY", true);
        when(dataScopes.currentUserScope()).thenReturn(new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        doReturn(List.of(candidate)).when(jdbc).query(contains("restore_execution_count"), any(RowMapper.class), any(Object[].class));
        when(jdbc.queryForObject(contains("SELECT COUNT(*)"), eq(Long.class), any(Object[].class))).thenReturn(1L);
        when(jdbc.query(contains("GROUP BY retention_reason"), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        var plan = service().preview(30, 3, 100);
        assertFalse(plan.candidates().get(0).eligible());
        assertEquals("FILE_UNAVAILABLE", plan.candidates().get(0).reason());
    }
    @Test
    void systemPreviewUsesSamePolicyWithoutRequiringInteractiveIdentity() {
        doReturn(List.of()).when(jdbc).query(anyString(), any(RowMapper.class), any(Object[].class));
        when(jdbc.queryForObject(contains("SELECT COUNT(*)"), eq(Long.class), any(Object[].class))).thenReturn(0L);
        when(jdbc.query(contains("GROUP BY retention_reason"), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());

        var plan = service().previewForSystem(30, 3, 200);

        assertEquals(0, plan.totalArtifacts());
        verifyNoInteractions(authorization);
    }

    @Test
    void sqlRequiresAllIndependentSafetyEvidenceBeforeEligibility() {
        when(dataScopes.currentUserScope()).thenReturn(new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        doReturn(List.of()).when(jdbc).query(anyString(), any(RowMapper.class), any(Object[].class));
        when(jdbc.queryForObject(contains("SELECT COUNT(*)"), eq(Long.class), any(Object[].class))).thenReturn(0L);
        service().preview(45, 5, 50);

        var sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc, times(2)).query(sql.capture(), any(RowMapper.class), any(Object[].class));
        assertTrue(sql.getAllValues().get(0).contains("retention_rank <= ?"));
        assertTrue(sql.getAllValues().get(0).contains("JOIN duno_user owner"));
        assertTrue(sql.getAllValues().get(0).contains("actor_department_tree"));
        assertTrue(sql.getAllValues().get(0).contains("status <> 'ATTESTED'"));
        assertTrue(sql.getAllValues().get(0).contains("latest_verification_status"));
        assertTrue(sql.getAllValues().get(0).contains("latest_archive_status"));
        assertTrue(sql.getAllValues().get(0).contains("restore_execution_count > 0"));
        assertTrue(sql.getAllValues().get(0).contains("active_reservation"));
        assertTrue(sql.getAllValues().get(0).contains("active_quarantine"));
        assertTrue(sql.getAllValues().get(0).contains("ALREADY_RESERVED"));
        assertTrue(sql.getAllValues().get(0).contains("QUARANTINE_ALREADY_EXISTS"));
        assertTrue(sql.getAllValues().get(0).contains("storage_reference NOT LIKE 'local://%'"));
        assertTrue(sql.getAllValues().get(0).contains("ORDER BY (retention_reason = 'ELIGIBLE_PREVIEW_ONLY') DESC"));
        assertFalse(sql.getValue().toUpperCase().contains("DELETE FROM"));
    }
}
