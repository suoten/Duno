package io.duno.server.developer;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BackupQuarantineDeletionReviewServiceTest {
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
    void pendingQueueAcceptsOnlyKnownEvidenceFilters() {
        assertNull(BackupQuarantineDeletionReviewService.validateAssessmentFilter(null));
        assertEquals("PRESENT_MATCH",
                BackupQuarantineDeletionReviewService.validateAssessmentFilter(" present_match "));
        assertThrows(IllegalArgumentException.class,
                () -> BackupQuarantineDeletionReviewService.validateAssessmentFilter("UNKNOWN"));
    }

    @Test
    void onlyExactManifestMatchCanBeMarkedRetryEligible() {
        assertTrue(BackupQuarantineDeletionReviewService.isRetryEligible("PRESENT_MATCH"));
        for (String assessment : new String[] {
                "PRESENT_MISMATCH", "MISSING", "UNSAFE_PATH", "UNAVAILABLE", null
        }) {
            assertFalse(BackupQuarantineDeletionReviewService.isRetryEligible(assessment));
        }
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
