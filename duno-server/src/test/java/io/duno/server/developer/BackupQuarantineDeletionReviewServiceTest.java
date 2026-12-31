package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class BackupQuarantineDeletionReviewServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);

    private BackupQuarantineDeletionReviewService service() {
        return new BackupQuarantineDeletionReviewService(jdbc, authorization, dataScopes, "/tmp/duno");
    }

    @Test
    void reviewHistoryIsFilteredByArtifactOwnerScope() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        doReturn(java.util.List.of()).when(jdbc).query(contains("actor_department_tree"),
                any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));

        assertTrue(service().list(20).isEmpty());

        var sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
        assertTrue(sql.getValue().contains("JOIN duno_backup_quarantine_deletion_execution"));
        assertTrue(sql.getValue().contains("JOIN duno_backup_artifact"));
        assertTrue(sql.getValue().contains("actor_department_tree"));
    }

    @Test
    void reviewQueueRequiresCurrentScopeAndFiltersByArtifactOwner() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, true, false));
        doReturn(java.util.List.of()).when(jdbc).query(contains("FROM duno_backup_quarantine_deletion_execution e"),
                any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));

        assertTrue(service().pending(20, null).isEmpty());

        var sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
        assertTrue(sql.getValue().contains("JOIN duno_backup_artifact"));
        assertTrue(sql.getValue().contains("owner.department_id = ?"));
    }

    @Test
    void reviewQueueFailsClosedWhenScopeCannotBeResolved() {
        when(dataScopes.currentUserScope()).thenReturn(null);
        assertThrows(IdentityAccessDeniedException.class, () -> service().pendingSummary());
        verifyNoInteractions(jdbc);
    }

    @Test
    void acceptsOnlyKnownReviewDispositions() {
        assertDoesNotThrow(() -> BackupQuarantineDeletionReviewService.validateDecision(
                "RETRY_APPROVED", "Digest and size verified independently"));
        assertDoesNotThrow(() -> BackupQuarantineDeletionReviewService.validateDecision(
                "ESCALATED", "Storage administrator investigation required"));
        assertThrows(IllegalArgumentException.class, () ->
                BackupQuarantineDeletionReviewService.validateDecision("DELETE_ANYWAY", "reason"));
    }

    @Test
    void stagedRestoreDispositionReturnsWorkflowToQuarantinedAndCancelsApproval() {
        assertTrue(BackupQuarantineDeletionReviewService.restoresQuarantineAfterReview("RESTORE_STAGED"));
        assertFalse(BackupQuarantineDeletionReviewService.restoresQuarantineAfterReview("RETRY_APPROVED"));
        assertFalse(BackupQuarantineDeletionReviewService.restoresQuarantineAfterReview("ESCALATED"));
    }

    @Test
    void acceptsReviewedRestoreOfAnInterruptedStagedFile() {
        assertDoesNotThrow(() -> BackupQuarantineDeletionReviewService.validateDecision(
                "RESTORE_STAGED", "Restore exact staged file to its quarantine path"));
    }

    @Test
    void stagedEvidenceCanBeFilteredAndIsNotRetryEligible() {
        assertEquals("STAGED_MATCH",
                BackupQuarantineDeletionReviewService.validateAssessmentFilter("staged_match"));
        assertEquals("AMBIGUOUS_COPIES",
                BackupQuarantineDeletionReviewService.validateAssessmentFilter("ambiguous_copies"));
        assertFalse(BackupQuarantineDeletionReviewService.isRetryEligible(
                "EXECUTION_INTERRUPTED", "STAGED_MATCH"));
        assertTrue(BackupQuarantineDeletionReviewService.recommendedAction(
                "EXECUTION_INTERRUPTED", "STAGED_MATCH").contains("RESTORE_STAGED"));
    }

    @Test
    void stagedEvidenceCategoriesAreVisibleAndNeverRetryEligible() {
        for (String assessment : new String[] {"STAGED_MATCH", "STAGED_MISMATCH"}) {
            assertEquals(assessment,
                    BackupQuarantineDeletionReviewService.validateAssessmentFilter(assessment.toLowerCase()));
            assertFalse(BackupQuarantineDeletionReviewService.isRetryEligible(
                    "EXECUTION_INTERRUPTED", assessment));
        }
        assertTrue(BackupQuarantineDeletionReviewService.recommendedAction(
                "EXECUTION_INTERRUPTED", "STAGED_MATCH").contains("RESTORE_STAGED"));
        assertTrue(BackupQuarantineDeletionReviewService.recommendedAction(
                "EXECUTION_INTERRUPTED", "STAGED_MISMATCH").contains("禁止"));
        assertTrue(BackupQuarantineDeletionReviewService.recommendedAction(
                "EXECUTION_INTERRUPTED", "AMBIGUOUS_COPIES").contains("禁止恢复"));
    }

    @Test
    void reviewReasonMustBePresentAndBounded() {
        assertThrows(IllegalArgumentException.class, () ->
                BackupQuarantineDeletionReviewService.validateDecision("ESCALATED", " "));
        assertThrows(IllegalArgumentException.class, () ->
                BackupQuarantineDeletionReviewService.validateDecision("ESCALATED", "x".repeat(501)));
    }

    @Test
    void reviewerMustBeIndependentFromAllThreeDeletionActors() {
        assertDoesNotThrow(() ->
                BackupQuarantineDeletionReviewService.validateIndependentReviewer(40, 10, 20, 30));
        assertThrows(IllegalStateException.class, () ->
                BackupQuarantineDeletionReviewService.validateIndependentReviewer(10, 10, 20, 30));
        assertThrows(IllegalStateException.class, () ->
                BackupQuarantineDeletionReviewService.validateIndependentReviewer(20, 10, 20, 30));
        assertThrows(IllegalStateException.class, () ->
                BackupQuarantineDeletionReviewService.validateIndependentReviewer(30, 10, 20, 30));
        assertThrows(IllegalStateException.class, () ->
                BackupQuarantineDeletionReviewService.validateIndependentReviewer(0, 10, 20, 30));
    }

    @Test
    void pendingQueueAcceptsUnclassifiedLegacyEvidenceFilter() {
        assertNull(BackupQuarantineDeletionReviewService.validateAssessmentFilter(null));
        assertEquals("PRESENT_MATCH",
                BackupQuarantineDeletionReviewService.validateAssessmentFilter(" present_match "));
        assertEquals("UNCLASSIFIED",
                BackupQuarantineDeletionReviewService.validateAssessmentFilter("unclassified"));
        assertThrows(IllegalArgumentException.class,
                () -> BackupQuarantineDeletionReviewService.validateAssessmentFilter("UNKNOWN"));
    }

    @Test
    void legacyFailuresWithoutEvidenceCanOnlyBeEscalated() {
        assertDoesNotThrow(() ->
                BackupQuarantineDeletionReviewService.validateEvidenceDisposition("ESCALATED", null));
        assertThrows(IllegalStateException.class, () ->
                BackupQuarantineDeletionReviewService.validateEvidenceDisposition("RETRY_APPROVED", null));
        assertThrows(IllegalStateException.class, () ->
                BackupQuarantineDeletionReviewService.validateEvidenceDisposition("RESTORE_STAGED", null));
        assertDoesNotThrow(() ->
                BackupQuarantineDeletionReviewService.validateEvidenceDisposition("RETRY_APPROVED", "PRESENT_MATCH"));
    }

    @Test
    void onlyExactManifestMatchCanBeMarkedRetryEligible() {
        assertTrue(BackupQuarantineDeletionReviewService.isRetryEligible("PRESENT_MATCH"));
        assertTrue(BackupQuarantineDeletionReviewService.isRetryEligible("EXECUTION_INTERRUPTED", "PRESENT_MATCH"));
        assertTrue(BackupQuarantineDeletionReviewService.isRetryEligible("FILESYSTEM_DELETE_FAILED", "PRESENT_MATCH"));
        assertFalse(BackupQuarantineDeletionReviewService.isRetryEligible("DELETE_VALIDATION_FAILED", "PRESENT_MATCH"));
        for (String assessment : new String[] {
                "PRESENT_MISMATCH", "AMBIGUOUS_COPIES", "MISSING", "UNSAFE_PATH", "UNAVAILABLE", null
        }) {
            assertFalse(BackupQuarantineDeletionReviewService.isRetryEligible("FILESYSTEM_DELETE_FAILED", assessment));
        }
        assertTrue(BackupQuarantineDeletionReviewService.isReviewableError("DELETE_VALIDATION_FAILED"));
        assertFalse(BackupQuarantineDeletionReviewService.isReviewableError("UNKNOWN_FAILURE"));
        assertTrue(BackupQuarantineDeletionReviewService.recommendedAction(
                "DELETE_VALIDATION_FAILED", "PRESENT_MATCH").contains("不允许自动重试"));
    }

    @Test
    void everyEvidenceCategoryHasAConservativeOperatorAction() {
        assertTrue(BackupQuarantineDeletionReviewService.recommendedAction("PRESENT_MATCH").contains("独立审核人"));
        for (String assessment : new String[] {
                "PRESENT_MISMATCH", "MISSING", "UNSAFE_PATH", "UNAVAILABLE"
        }) {
            assertTrue(BackupQuarantineDeletionReviewService.recommendedAction(assessment).contains("禁止"));
        }
        assertTrue(BackupQuarantineDeletionReviewService.recommendedAction("UNKNOWN").contains("升级"));
    }
}
