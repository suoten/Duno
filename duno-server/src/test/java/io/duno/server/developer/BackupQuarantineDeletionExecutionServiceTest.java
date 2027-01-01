package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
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
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    private BackupQuarantineDeletionExecutionService service() {
        return new BackupQuarantineDeletionExecutionService(jdbc, authorization, dataScopes, "/tmp/duno",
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
    void rejectsMissingOrOutOfRangeIntegrityEvidenceAgeBeforeDatabaseAccess() {
        var missing = new BackupQuarantineDeletionExecutionService(jdbc, authorization, dataScopes, "/tmp/duno",
                null, Duration.ofHours(2), transactions);
        var zero = new BackupQuarantineDeletionExecutionService(jdbc, authorization, dataScopes, "/tmp/duno",
                Duration.ZERO, Duration.ofHours(2), transactions);
        var negative = new BackupQuarantineDeletionExecutionService(jdbc, authorization, dataScopes, "/tmp/duno",
                Duration.ofSeconds(-1), Duration.ofHours(2), transactions);
        var tooLong = new BackupQuarantineDeletionExecutionService(jdbc, authorization, dataScopes, "/tmp/duno",
                Duration.ofDays(1).plusNanos(1), Duration.ofHours(2), transactions);

        assertThrows(IllegalStateException.class, () -> missing.execute(1));
        assertThrows(IllegalStateException.class, () -> zero.execute(1));
        assertThrows(IllegalStateException.class, () -> negative.execute(1));
        assertThrows(IllegalStateException.class, () -> tooLong.execute(1));
        verifyNoInteractions(jdbc, transactions);
    }

    @Test
    void rejectsMissingOrOutOfRangeDeletionTimeoutBeforeDatabaseAccess() {
        var missing = new BackupQuarantineDeletionExecutionService(jdbc, authorization, dataScopes, "/tmp/duno",
                Duration.ofHours(24), null, transactions);
        var zero = new BackupQuarantineDeletionExecutionService(jdbc, authorization, dataScopes, "/tmp/duno",
                Duration.ofHours(24), Duration.ZERO, transactions);
        var negative = new BackupQuarantineDeletionExecutionService(jdbc, authorization, dataScopes, "/tmp/duno",
                Duration.ofHours(24), Duration.ofSeconds(-1), transactions);
        var tooLong = new BackupQuarantineDeletionExecutionService(jdbc, authorization, dataScopes, "/tmp/duno",
                Duration.ofHours(24), Duration.ofDays(7).plusNanos(1), transactions);

        assertThrows(IllegalStateException.class, () -> missing.execute(1));
        assertThrows(IllegalStateException.class, () -> zero.execute(1));
        assertThrows(IllegalStateException.class, () -> negative.execute(1));
        assertThrows(IllegalStateException.class, () -> tooLong.execute(1));
        verifyNoInteractions(jdbc, transactions);
    }

    @Test
    void refusesPhysicalDeletionWhenLocalStorageRootIsNotConfigured() {
        var unconfigured = new BackupQuarantineDeletionExecutionService(jdbc, authorization, dataScopes, " ",
                Duration.ofHours(24), Duration.ofHours(2), transactions);

        assertThrows(IllegalStateException.class, () -> unconfigured.execute(1));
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
    void executionHistoryFiltersByArtifactOwnerScope() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        doReturn(java.util.List.of()).when(jdbc).query(contains("actor_department_tree"),
                any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));

        assertTrue(service().list(20).isEmpty());

        var sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
        assertTrue(sql.getValue().contains("JOIN duno_backup_artifact"));
        assertTrue(sql.getValue().contains("JOIN duno_user owner"));
        assertTrue(sql.getValue().contains("owner.department_id IN (SELECT id FROM actor_department_tree)"));
    }

    @Test
    void listingLimitIsBounded() {
        assertThrows(IllegalArgumentException.class, () -> service().list(201));
        verifyNoInteractions(jdbc);
    }

    @Test
    void refusesExecutionWhenStorageIsNotConfigured() {
        BackupQuarantineDeletionExecutionService invalid =
                new BackupQuarantineDeletionExecutionService(jdbc, authorization, dataScopes, "",
                        Duration.ofHours(24), Duration.ofHours(2), transactions);
        assertThrows(IllegalStateException.class, () -> invalid.execute(1));
        verifyNoInteractions(jdbc, transactions);
    }

    @Test
    void refusesInvalidIntegrityEvidenceAge() {
        BackupQuarantineDeletionExecutionService invalid =
                new BackupQuarantineDeletionExecutionService(jdbc, authorization, dataScopes, "/tmp/duno",
                        Duration.ofDays(2), Duration.ofHours(2), transactions);
        assertThrows(IllegalStateException.class, () -> invalid.execute(1));
        verifyNoInteractions(jdbc, transactions);
    }
    @Test
    void executionHistoryExposesEvaluationProvenance() {
        BackupQuarantineDeletionExecutionService.Execution execution =
                new BackupQuarantineDeletionExecutionService.Execution(1, 2, 3, 4, 44L,
                        "SUCCEEDED", "a".repeat(64), 10, Instant.EPOCH, Instant.EPOCH,
                        Instant.EPOCH.plusSeconds(1), 5, null, null, null, null, null, null, null);
        assertEquals(44L, execution.evaluationId());
    }

    @Test
    void interruptedFileEvidenceDistinguishesExactMatchFromChangedContent() {
        var match = BackupQuarantineDeletionExecutionService.classifyRecoveryEvidence(
                "a".repeat(64), 10, "a".repeat(64), 10);
        assertEquals("PRESENT_MATCH", match.assessment());
        assertEquals("a".repeat(64), match.observedSha256());
        assertEquals(10L, match.observedSizeBytes());

        var digestMismatch = BackupQuarantineDeletionExecutionService.classifyRecoveryEvidence(
                "a".repeat(64), 10, "b".repeat(64), 10);
        assertEquals("PRESENT_MISMATCH", digestMismatch.assessment());

        var sizeMismatch = BackupQuarantineDeletionExecutionService.classifyRecoveryEvidence(
                "a".repeat(64), 10, "a".repeat(64), 11);
        assertEquals("PRESENT_MISMATCH", sizeMismatch.assessment());
    }

    @Test
    void executionHistoryExposesOneTimeRetryApprovalProvenance() {
        BackupQuarantineDeletionExecutionService.Execution execution =
                new BackupQuarantineDeletionExecutionService.Execution(83, 2, 3, 4, 44L,
                        "PREPARING", "a".repeat(64), 10, Instant.EPOCH, Instant.EPOCH,
                        null, 9, null, null, null, null, null, 81L, 79L);
        assertEquals(81L, execution.retryReviewId());
        assertEquals(79L, execution.retryOfExecutionId());
    }

    @Test
    void executionHistoryExposesInterruptionRecoveryEvidence() {
        BackupQuarantineDeletionExecutionService.Execution execution =
                new BackupQuarantineDeletionExecutionService.Execution(1, 2, 3, 4, 44L,
                        "FAILED", "a".repeat(64), 10, Instant.EPOCH, Instant.EPOCH,
                        Instant.EPOCH.plusSeconds(1), 5, "EXECUTION_INTERRUPTED",
                        "PRESENT_MATCH", Instant.EPOCH.plusSeconds(2), "a".repeat(64), 10L, 81L, 79L);
        assertEquals("PRESENT_MATCH", execution.recoveryAssessment());
        assertEquals(Instant.EPOCH.plusSeconds(2), execution.recoveryCheckedAt());
    }

    @Test
    void stagedEvidencePreservesUnsafeAndUnavailableClassifications() {
        var match = BackupQuarantineDeletionExecutionService.classifyStagedEvidence(
                new BackupQuarantineDeletionExecutionService.RecoveryEvidence(
                        "PRESENT_MATCH", "a".repeat(64), 10L));
        assertEquals("STAGED_MATCH", match.assessment());

        var mismatch = BackupQuarantineDeletionExecutionService.classifyStagedEvidence(
                new BackupQuarantineDeletionExecutionService.RecoveryEvidence(
                        "PRESENT_MISMATCH", "b".repeat(64), 10L));
        assertEquals("STAGED_MISMATCH", mismatch.assessment());

        for (String assessment : new String[] {"UNSAFE_PATH", "UNAVAILABLE"}) {
            var preserved = BackupQuarantineDeletionExecutionService.classifyStagedEvidence(
                    new BackupQuarantineDeletionExecutionService.RecoveryEvidence(assessment, null, null));
            assertEquals(assessment, preserved.assessment());
        }
    }

    @Test
    void recoveryLocationDetectsBothOriginalAndStagedCopiesAsAmbiguous() {
        assertEquals("AMBIGUOUS_COPIES",
                BackupQuarantineDeletionExecutionService.classifyRecoveryLocation(true, true));
        assertEquals("STAGED",
                BackupQuarantineDeletionExecutionService.classifyRecoveryLocation(false, true));
        assertEquals("ORIGINAL",
                BackupQuarantineDeletionExecutionService.classifyRecoveryLocation(true, false));
        assertEquals("MISSING",
                BackupQuarantineDeletionExecutionService.classifyRecoveryLocation(false, false));
    }

    @Test
    void recoveryLocationOnlyTreatsTwoNamesForTheSameFileAsRecoverableStagedEvidence() {
        assertEquals("STAGED",
                BackupQuarantineDeletionExecutionService.classifyRecoveryLocation(true, true, true),
                "same-inode original and staged names are the interrupted hard-link publication window");
        assertEquals("AMBIGUOUS_COPIES",
                BackupQuarantineDeletionExecutionService.classifyRecoveryLocation(true, true, false),
                "independent files remain ambiguous even if their contents happen to match");
        assertEquals("AMBIGUOUS_COPIES",
                BackupQuarantineDeletionExecutionService.classifyRecoveryLocation(true, true),
                "the legacy classifier remains conservative when same-file identity is unknown");
    }

    @Test
    void staleTimeoutIncludesFiveMinuteGracePeriod() {
        assertEquals(Duration.ofHours(2).plusMinutes(5).toMillis(),
                BackupQuarantineDeletionExecutionService.staleAfterMillis(Duration.ofHours(2)));
    }

    @Test
    void stagedExecutionFileNamesAreStrictlyParsedAndOverflowSafe() {
        assertEquals(42L, BackupQuarantineStagedFileCleaner.executionIdFromStagedFileName("42.pending"));
        assertNull(BackupQuarantineStagedFileCleaner.executionIdFromStagedFileName("0.pending"));
        assertNull(BackupQuarantineStagedFileCleaner.executionIdFromStagedFileName("../42.pending"));
        assertNull(BackupQuarantineStagedFileCleaner.executionIdFromStagedFileName("42.pending.bak"));
        assertNull(BackupQuarantineStagedFileCleaner.executionIdFromStagedFileName("999999999999999999999999.pending"));
        assertNull(BackupQuarantineStagedFileCleaner.executionIdFromStagedFileName(null));
    }

    @Test
    void rejectsNonPositiveOrOverflowingReconciliationTimeout() {
        assertThrows(IllegalStateException.class,
                () -> BackupQuarantineDeletionExecutionService.staleAfterMillis(Duration.ZERO));
        assertThrows(IllegalStateException.class,
                () -> BackupQuarantineDeletionExecutionService.staleAfterMillis(Duration.ofSeconds(Long.MAX_VALUE)));
    }

    @Test
    void interruptedReconciliationAppendsSystemAuditWithImmutableRecoveryEvidence() {
        doReturn(1).when(jdbc).update(anyString(), any(Object[].class));

        service().appendInterruptedAudit(91L);

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sql.capture(), any(Object[].class));
        assertTrue(sql.getValue().contains("BACKUP_QUARANTINE_FILE_DELETE_INTERRUPTED"));
        assertTrue(sql.getValue().contains("actor_user_id, subject_user_id"));
        assertTrue(sql.getValue().contains("'expectedSha256'"));
        assertTrue(sql.getValue().contains("'observedSha256'"));
        assertTrue(sql.getValue().contains("'deletionExecutionId'"));
        assertTrue(sql.getValue().contains("e.status = 'FAILED'"));
        assertTrue(sql.getValue().contains("e.error_code = 'EXECUTION_INTERRUPTED'"));
        assertTrue(sql.getValue().contains("e.recovery_checked_at IS NOT NULL"));
    }

    @Test
    void interruptedReconciliationRollsBackWhenSystemAuditCannotBeAppended() {
        doReturn(0).when(jdbc).update(anyString(), any(Object[].class));

        assertThrows(IllegalStateException.class, () -> service().appendInterruptedAudit(92L));
    }

    @Test
    void reconciliationRunHistoryRequiresReadPermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service().listReconciliationRuns(20));
        verifyNoInteractions(jdbc);
    }

    @Test
    void reconciliationRunHistoryLimitIsBoundedBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service().listReconciliationRuns(0));
        assertThrows(IllegalArgumentException.class, () -> service().listReconciliationRuns(201));
        verifyNoInteractions(jdbc);
    }

    @Test
    void reconciliationHistoryRequiresAllScopeEvenWithReadPermission() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, true, false));
        assertThrows(IdentityAccessDeniedException.class, () -> service().listReconciliationRuns(20));
        verifyNoInteractions(jdbc);
    }

    @Test
    void reconciliationHistoryRejectsInvalidOutcomesAndNegativeDurations() {
        assertThrows(IllegalArgumentException.class,
                () -> service().recordReconciliationRun(null, -1, "FAILED", "RECONCILIATION_FAILED"));
        assertThrows(IllegalArgumentException.class,
                () -> service().recordReconciliationRun(null, 1, "FAILED", null));
        assertThrows(IllegalArgumentException.class,
                () -> service().recordReconciliationRun(null, 1, "SUCCESS", "UNEXPECTED"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void reconciliationStatusRequiresReadPermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);

        assertThrows(IdentityAccessDeniedException.class, () -> service().reconciliationStatus());

        verifyNoInteractions(jdbc);
    }

    @Test
    void reconciliationStatusRequiresAllScopeEvenWithReadPermission() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        assertThrows(IdentityAccessDeniedException.class, () -> service().reconciliationStatus());
        verifyNoInteractions(jdbc);
    }

    @Test
    void reconciliationStatusExposesStaleCandidatesAndManualReviewBacklog() {
        var expected = new BackupQuarantineDeletionExecutionService.ReconciliationStatus(
                3, 1, Instant.EPOCH, 4, 1, 1, 1, 1,
                1, 1, 1, 1, Duration.ofHours(2).plusMinutes(5).toMillis(),
                new BackupQuarantineStagedFileCleaner.Inventory(false, 0, 0, 0, null, 0));
        when(dataScopes.currentUserScope()).thenReturn(new UserDataScopeService.UserScope(1L, 1L, true, false, false));
        doReturn(expected).when(jdbc).queryForObject(
                anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));

        var actual = new BackupQuarantineDeletionExecutionService(jdbc, authorization, dataScopes, "",
                Duration.ofHours(24), Duration.ofHours(2), transactions).reconciliationStatus();

        assertEquals(expected, actual);
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(sql.capture(),
                any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
        assertTrue(sql.getValue().contains("stale_heartbeat_candidates"));
        assertTrue(sql.getValue().contains("awaiting_manual_review"));
        assertTrue(sql.getValue().contains("STAGED_MATCH"));
        assertTrue(sql.getValue().contains("AMBIGUOUS_COPIES"));
        assertTrue(sql.getValue().contains("PRESENT_MATCH"));
        assertTrue(sql.getValue().contains("PRESENT_MISMATCH"));
        assertTrue(sql.getValue().contains("MISSING"));
        assertTrue(sql.getValue().contains("AS unclassified"));
        assertTrue(sql.getValue().contains("NOT EXISTS (SELECT 1 FROM duno_backup_quarantine_deletion_review"));
        assertFalse(sql.getValue().contains("recovery_assessment IS NOT NULL"),
                "legacy failed executions without recovery assessment must remain in the manual-review backlog");
    }

}
