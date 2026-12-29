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
}
