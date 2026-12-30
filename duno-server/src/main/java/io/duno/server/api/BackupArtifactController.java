package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.developer.BackupArtifactService;
import io.duno.server.developer.BackupArtifactVerificationService;
import io.duno.server.developer.BackupArtifactStorageService;
import io.duno.server.developer.PostgresBackupExecutionService;
import io.duno.server.developer.BackupArchiveInspectionService;
import io.duno.server.developer.PostgresRestoreExecutionService;
import io.duno.server.developer.RestoreReportService;
import io.duno.server.developer.BackupRetentionService;
import io.duno.server.developer.BackupRetentionEvaluationService;
import io.duno.server.developer.BackupOperationalAlertService;
import io.duno.server.developer.BackupOperationalAlertSlaService;
import io.duno.server.developer.BackupRetentionPolicyService;
import io.duno.server.developer.BackupRetentionReservationService;
import io.duno.server.developer.BackupQuarantineService;
import io.duno.server.developer.BackupQuarantineDeletionApprovalService;
import io.duno.server.developer.BackupQuarantineDeletionExecutionService;
import io.duno.server.developer.BackupQuarantineDeletionReviewService;
import io.duno.server.developer.BackupStorageCapacityService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.http.MediaType;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@Validated
@RequestMapping("/api/v1/developer/backup-artifacts")
public class BackupArtifactController {
    private final BackupArtifactService backups;
    private final PostgresBackupExecutionService postgresBackup;
    private final BackupArchiveInspectionService archiveInspection;
    private final PostgresRestoreExecutionService restoreExecution;
    private final RestoreReportService restoreReports;
    private final BackupArtifactStorageService storage;
    private final BackupArtifactVerificationService verification;
    private final BackupRetentionService retention;
    private final BackupRetentionReservationService retentionReservations;
    private final BackupQuarantineService quarantine;
    private final BackupQuarantineDeletionApprovalService deletionApprovals;
    private final BackupQuarantineDeletionExecutionService deletionExecutions;
    private final BackupQuarantineDeletionReviewService deletionReviews;
    private final BackupStorageCapacityService storageCapacity;
    private final BackupRetentionEvaluationService retentionEvaluations;
    private final BackupOperationalAlertService operationalAlerts;
    private final BackupOperationalAlertSlaService operationalAlertSla;
    private final BackupRetentionPolicyService retentionPolicies;

    public BackupArtifactController(BackupArtifactService backups, BackupArtifactVerificationService verification,
                                    BackupArtifactStorageService storage, PostgresBackupExecutionService postgresBackup,
                                    BackupArchiveInspectionService archiveInspection, PostgresRestoreExecutionService restoreExecution,
                                    RestoreReportService restoreReports, BackupRetentionService retention,
                                    BackupRetentionReservationService retentionReservations,
                                    BackupQuarantineService quarantine,
                                    BackupQuarantineDeletionApprovalService deletionApprovals,
                                    BackupQuarantineDeletionExecutionService deletionExecutions,
                                    BackupQuarantineDeletionReviewService deletionReviews,
                                    BackupStorageCapacityService storageCapacity,
                                    BackupRetentionEvaluationService retentionEvaluations,
                                    BackupOperationalAlertService operationalAlerts,
                                    BackupOperationalAlertSlaService operationalAlertSla,
                                    BackupRetentionPolicyService retentionPolicies) {
        this.backups = backups;
        this.verification = verification;
        this.storage = storage;
        this.postgresBackup = postgresBackup;
        this.archiveInspection = archiveInspection;
        this.restoreExecution = restoreExecution;
        this.restoreReports = restoreReports;
        this.retention = retention;
        this.retentionReservations = retentionReservations;
        this.quarantine = quarantine;
        this.deletionApprovals = deletionApprovals;
        this.deletionExecutions = deletionExecutions;
        this.deletionReviews = deletionReviews;
        this.storageCapacity = storageCapacity;
        this.retentionEvaluations = retentionEvaluations;
        this.operationalAlerts = operationalAlerts;
        this.operationalAlertSla = operationalAlertSla;
        this.retentionPolicies = retentionPolicies;
    }

    @GetMapping
    public ApiResponse<List<BackupArtifactService.BackupArtifact>> list(
            @RequestParam(defaultValue = "100") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(backups.list(limit), traceId(request));
    }

    @PostMapping
    public ApiResponse<BackupArtifactService.BackupArtifact> register(
            @Valid @RequestBody RegisterRequest body, HttpServletRequest request) {
        return ApiResponse.ok(backups.register(body.storageReference(), body.sha256(),
                body.sizeBytes(), body.backupKind()), traceId(request));
    }

    @GetMapping("/storage-capacity")
    public ApiResponse<BackupStorageCapacityService.StorageCapacity> storageCapacity(HttpServletRequest request) {
        return ApiResponse.ok(storageCapacity.inspect(), traceId(request));
    }

    @GetMapping("/storage-capacity/history")
    public ApiResponse<List<BackupStorageCapacityService.CapacitySample>> storageCapacityHistory(
            @RequestParam(defaultValue = "96") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(storageCapacity.history(limit), traceId(request));
    }

    @GetMapping("/operational-alerts")
    public ApiResponse<List<BackupOperationalAlertService.Alert>> operationalAlerts(
            @RequestParam(defaultValue = "100") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(operationalAlerts.history(limit), traceId(request));
    }

    @GetMapping("/operational-alerts/assignees")
    public ApiResponse<List<BackupOperationalAlertService.AlertAssigneeCandidate>> operationalAlertAssignees(
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "20") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(operationalAlerts.searchAssignees(keyword, limit), traceId(request));
    }

    @GetMapping("/operational-alerts/mine")
    public ApiResponse<List<BackupOperationalAlertService.Alert>> myOperationalAlerts(
            @RequestParam(defaultValue = "100") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(operationalAlerts.assignedToCurrentUser(limit), traceId(request));
    }

    @GetMapping("/operational-alerts/notifications")
    public ApiResponse<BackupOperationalAlertService.NotificationInbox> operationalAlertNotifications(
            @RequestParam(defaultValue = "50") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(operationalAlerts.notifications(limit), traceId(request));
    }

    @PostMapping("/operational-alerts/notifications/{notificationId}/read")
    public ApiResponse<Boolean> markOperationalAlertNotificationRead(
            @PathVariable long notificationId, HttpServletRequest request) {
        return ApiResponse.ok(operationalAlerts.markNotificationRead(notificationId), traceId(request));
    }

    @PostMapping("/operational-alerts/notifications/read-all")
    public ApiResponse<Integer> markAllOperationalAlertNotificationsRead(HttpServletRequest request) {
        return ApiResponse.ok(operationalAlerts.markAllNotificationsRead(), traceId(request));
    }

    @GetMapping("/operational-alerts/sla-performance")
    public ApiResponse<List<BackupOperationalAlertSlaService.AssigneePerformance>> operationalAlertSlaPerformance(
            @RequestParam(defaultValue = "50") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(operationalAlertSla.performance(limit), traceId(request));
    }

    @GetMapping("/operational-alerts/metrics")
    public ApiResponse<BackupOperationalAlertService.AlertMetrics> operationalAlertMetrics(
            HttpServletRequest request) {
        return ApiResponse.ok(operationalAlerts.metrics(), traceId(request));
    }

    @GetMapping("/operational-alerts/{alertId}/escalations")
    public ApiResponse<List<BackupOperationalAlertSlaService.Escalation>> operationalAlertEscalations(
            @PathVariable long alertId, @RequestParam(defaultValue = "50") @Min(1) int limit,
            HttpServletRequest request) {
        return ApiResponse.ok(operationalAlertSla.history(alertId, limit), traceId(request));
    }

    @PostMapping("/operational-alerts/{alertId}/assign")
    public ApiResponse<BackupOperationalAlertService.Alert> assignOperationalAlert(
            @PathVariable long alertId, @Valid @RequestBody AlertAssignmentRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(operationalAlerts.assign(alertId, body.targetUserId(), body.note()),
                traceId(request));
    }

    @PostMapping("/operational-alerts/{alertId}/acknowledge")
    public ApiResponse<BackupOperationalAlertService.Alert> acknowledgeOperationalAlert(
            @PathVariable long alertId, @Valid @RequestBody AlertActionRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(operationalAlerts.acknowledge(alertId, body.note()), traceId(request));
    }

    @PostMapping("/operational-alerts/{alertId}/resolve")
    public ApiResponse<BackupOperationalAlertService.Alert> resolveOperationalAlert(
            @PathVariable long alertId, @Valid @RequestBody AlertActionRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(operationalAlerts.resolveManually(alertId, body.note()), traceId(request));
    }

    @GetMapping("/operational-alerts/{alertId}/actions")
    public ApiResponse<List<BackupOperationalAlertService.AlertAction>> operationalAlertActions(
            @PathVariable long alertId, @RequestParam(defaultValue = "50") @Min(1) int limit,
            HttpServletRequest request) {
        return ApiResponse.ok(operationalAlerts.actions(alertId, limit), traceId(request));
    }

    @GetMapping("/retention-policy")
    public ApiResponse<BackupRetentionPolicyService.PolicyVersion> retentionPolicy(HttpServletRequest request) {
        return ApiResponse.ok(retentionPolicies.current(), traceId(request));
    }

    @GetMapping("/retention-policy/versions")
    public ApiResponse<List<BackupRetentionPolicyService.PolicyVersion>> retentionPolicyVersions(
            @RequestParam(defaultValue = "50") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(retentionPolicies.history(limit), traceId(request));
    }

    @PostMapping("/retention-policy/versions")
    public ApiResponse<BackupRetentionPolicyService.PolicyVersion> createRetentionPolicyVersion(
            @Valid @RequestBody RetentionPolicyUpdateRequest body, HttpServletRequest request) {
        return ApiResponse.ok(retentionPolicies.createVersion(body.rules(), body.reason()), traceId(request));
    }

    @GetMapping("/retention-evaluations")
    public ApiResponse<List<BackupRetentionEvaluationService.EvaluationRun>> retentionEvaluations(
            @RequestParam(defaultValue = "50") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(retentionEvaluations.history(limit), traceId(request));
    }

    @GetMapping("/retention-plan")
    public ApiResponse<BackupRetentionService.RetentionPlan> retentionPlan(
            @RequestParam(defaultValue = "30") @Min(1) int minimumAgeDays,
            @RequestParam(defaultValue = "3") @Min(1) int retainLatestPerKind,
            @RequestParam(defaultValue = "100") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(retention.preview(minimumAgeDays, retainLatestPerKind, limit), traceId(request));
    }

    @PostMapping("/retention-evaluations/{evaluationId}/candidates/{artifactId}/reservation")
    public ApiResponse<BackupRetentionReservationService.Reservation> reserveEvaluatedCandidate(
            @PathVariable long evaluationId, @PathVariable long artifactId, HttpServletRequest request) {
        return ApiResponse.ok(retentionReservations.reserve(artifactId, evaluationId), traceId(request));
    }

    @GetMapping("/retention-reservations")
    public ApiResponse<List<BackupRetentionReservationService.Reservation>> retentionReservations(
            @RequestParam(defaultValue = "100") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(retentionReservations.list(limit), traceId(request));
    }

    @PostMapping("/retention-reservations/{reservationId}/release")
    public ApiResponse<BackupRetentionReservationService.Reservation> releaseRetentionReservation(
            @PathVariable long reservationId, HttpServletRequest request) {
        return ApiResponse.ok(retentionReservations.release(reservationId), traceId(request));
    }

    @PostMapping("/retention-evaluations/{evaluationId}/candidates/{artifactId}/quarantine")
    public ApiResponse<BackupQuarantineService.QuarantineRecord> quarantineEvaluatedCandidate(
            @PathVariable long evaluationId, @PathVariable long artifactId, HttpServletRequest request) {
        return ApiResponse.ok(quarantine.quarantine(artifactId, evaluationId), traceId(request));
    }

    @GetMapping("/quarantines")
    public ApiResponse<List<BackupQuarantineService.QuarantineRecord>> quarantines(
            @RequestParam(defaultValue = "100") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(quarantine.list(limit), traceId(request));
    }

    @PostMapping("/quarantines/{quarantineId}/restore-file")
    public ApiResponse<BackupQuarantineService.QuarantineRecord> restoreQuarantinedFile(
            @PathVariable long quarantineId, HttpServletRequest request) {
        return ApiResponse.ok(quarantine.restore(quarantineId), traceId(request));
    }

    @PostMapping("/quarantines/{quarantineId}/verify-integrity")
    public ApiResponse<BackupQuarantineService.QuarantineRecord> verifyQuarantinedFileIntegrity(
            @PathVariable long quarantineId, HttpServletRequest request) {
        return ApiResponse.ok(quarantine.verifyIntegrity(quarantineId), traceId(request));
    }

    @PostMapping("/quarantines/{quarantineId}/deletion-requests")
    public ApiResponse<BackupQuarantineDeletionApprovalService.DeletionRequest> requestQuarantineDeletion(
            @PathVariable long quarantineId, HttpServletRequest request) {
        return ApiResponse.ok(deletionApprovals.request(quarantineId), traceId(request));
    }

    @GetMapping("/quarantine-deletion-requests")
    public ApiResponse<List<BackupQuarantineDeletionApprovalService.DeletionRequest>> quarantineDeletionRequests(
            @RequestParam(defaultValue = "100") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(deletionApprovals.list(limit), traceId(request));
    }

    @PostMapping("/quarantine-deletion-requests/{requestId}/approve")
    public ApiResponse<BackupQuarantineDeletionApprovalService.DeletionRequest> approveQuarantineDeletion(
            @PathVariable long requestId, HttpServletRequest request) {
        return ApiResponse.ok(deletionApprovals.approve(requestId), traceId(request));
    }

    @PostMapping("/quarantine-deletion-requests/{requestId}/cancel")
    public ApiResponse<BackupQuarantineDeletionApprovalService.DeletionRequest> cancelQuarantineDeletion(
            @PathVariable long requestId, HttpServletRequest request) {
        return ApiResponse.ok(deletionApprovals.cancel(requestId), traceId(request));
    }

    @PostMapping("/quarantine-deletion-requests/{requestId}/execute")
    public ApiResponse<BackupQuarantineDeletionExecutionService.Execution> executeQuarantineDeletion(
            @PathVariable long requestId, HttpServletRequest request) {
        return ApiResponse.ok(deletionExecutions.execute(requestId), traceId(request));
    }

    @GetMapping("/quarantine-deletion-reconciliation/status")
    public ApiResponse<BackupQuarantineDeletionExecutionService.ReconciliationStatus>
            quarantineDeletionReconciliationStatus(HttpServletRequest request) {
        return ApiResponse.ok(deletionExecutions.reconciliationStatus(), traceId(request));
    }

    @GetMapping("/quarantine-deletion-reconciliation/runs")
    public ApiResponse<List<BackupQuarantineDeletionExecutionService.ReconciliationRun>>
            quarantineDeletionReconciliationRuns(
                    @RequestParam(defaultValue = "50") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(deletionExecutions.listReconciliationRuns(limit), traceId(request));
    }

    @GetMapping("/quarantine-deletion-executions")
    public ApiResponse<List<BackupQuarantineDeletionExecutionService.Execution>> quarantineDeletionExecutions(
            @RequestParam(defaultValue = "100") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(deletionExecutions.list(limit), traceId(request));
    }

    @PostMapping("/quarantine-deletion-executions/{executionId}/review")
    public ApiResponse<BackupQuarantineDeletionReviewService.Review> reviewQuarantineDeletionExecution(
            @PathVariable long executionId, @Valid @RequestBody DeletionReviewRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(deletionReviews.review(executionId, body.disposition(), body.reason()),
                traceId(request));
    }


    @GetMapping("/quarantine-deletion-reviews/pending")
    public ApiResponse<List<BackupQuarantineDeletionReviewService.PendingReview>> pendingQuarantineDeletionReviews(
            @RequestParam(defaultValue = "100") @Min(1) int limit,
            @RequestParam(required = false) String assessment, HttpServletRequest request) {
        return ApiResponse.ok(deletionReviews.pending(limit, assessment), traceId(request));
    }

    @GetMapping("/quarantine-deletion-reviews/pending/summary")
    public ApiResponse<BackupQuarantineDeletionReviewService.ReviewQueueSummary> pendingQuarantineDeletionReviewSummary(
            HttpServletRequest request) {
        return ApiResponse.ok(deletionReviews.pendingSummary(), traceId(request));
    }

    @GetMapping("/quarantine-deletion-reviews")
    public ApiResponse<List<BackupQuarantineDeletionReviewService.Review>> quarantineDeletionReviews(
            @RequestParam(defaultValue = "100") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(deletionReviews.list(limit), traceId(request));
    }

    @GetMapping("/executions")
    public ApiResponse<List<PostgresBackupExecutionService.ExecutionHistory>> executions(
            @RequestParam(defaultValue = "100") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(postgresBackup.listExecutions(limit), traceId(request));
    }

    @PostMapping(path = "/database/full", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<PostgresBackupExecutionService.ExecutionResult> createFullDatabaseBackup(
            HttpServletRequest request) {
        return ApiResponse.ok(postgresBackup.executeFullBackup(), traceId(request));
    }

    @PostMapping(path = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<BackupArtifactService.BackupArtifact> upload(
            @RequestPart("file") MultipartFile file,
            @RequestParam(defaultValue = "FULL") String backupKind, HttpServletRequest request) {
        return ApiResponse.ok(storage.upload(file, backupKind), traceId(request));
    }

    @PostMapping("/{artifactId}/attest")
    public ApiResponse<BackupArtifactService.BackupAttestation> attest(
            @PathVariable long artifactId, @Valid @RequestBody AttestRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(backups.attest(artifactId, body.observedSha256(),
                body.observedSizeBytes()), traceId(request));
    }

    @PostMapping("/{artifactId}/inspect-archive")
    public ApiResponse<BackupArchiveInspectionService.Inspection> inspectArchive(
            @PathVariable long artifactId, HttpServletRequest request) {
        return ApiResponse.ok(archiveInspection.inspect(artifactId), traceId(request));
    }

    @GetMapping("/{artifactId}/archive-inspections")
    public ApiResponse<List<BackupArchiveInspectionService.Inspection>> archiveInspections(
            @PathVariable long artifactId, @RequestParam(defaultValue = "100") @Min(1) int limit,
            HttpServletRequest request) {
        return ApiResponse.ok(archiveInspection.list(artifactId, limit), traceId(request));
    }

    @PostMapping("/{artifactId}/restore")
    public ApiResponse<PostgresRestoreExecutionService.RestoreResult> restore(
            @PathVariable long artifactId, HttpServletRequest request) {
        return ApiResponse.ok(restoreExecution.restore(artifactId), traceId(request));
    }

    @GetMapping("/restores")
    public ApiResponse<List<PostgresRestoreExecutionService.RestoreHistory>> restores(
            @RequestParam(defaultValue = "100") @Min(1) int limit, HttpServletRequest request) {
        return ApiResponse.ok(restoreExecution.list(limit), traceId(request));
    }

    @GetMapping("/{artifactId}/restore-report")
    public ApiResponse<RestoreReportService.RestoreReport> restoreReport(
            @PathVariable long artifactId, @RequestParam(defaultValue = "20") @Min(1) int limit,
            HttpServletRequest request) {
        return ApiResponse.ok(restoreReports.report(artifactId, limit), traceId(request));
    }

    @PostMapping("/{artifactId}/verify")
    public ApiResponse<BackupArtifactVerificationService.Verification> verify(
            @PathVariable long artifactId, HttpServletRequest request) {
        return ApiResponse.ok(verification.verify(artifactId), traceId(request));
    }


    @GetMapping("/{artifactId}/verifications")
    public ApiResponse<List<BackupArtifactVerificationService.Verification>> verifications(
            @PathVariable long artifactId, @RequestParam(defaultValue = "100") @Min(1) int limit,
            HttpServletRequest request) {
        return ApiResponse.ok(verification.list(artifactId, limit), traceId(request));
    }

    private static String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String id ? id : "unknown";
    }

    public record RegisterRequest(@NotBlank @Size(max = 512) String storageReference,
                                  @NotBlank @Size(min = 64, max = 64) String sha256,
                                  @Min(1) long sizeBytes, @NotBlank String backupKind) { }
    public record RetentionPolicyUpdateRequest(@Valid List<BackupRetentionPolicyService.PolicyRule> rules,
            @NotBlank @Size(max = 500) String reason) { }

    public record DeletionReviewRequest(@NotBlank String disposition,
            @NotBlank @Size(max = 500) String reason) { }

    public record AlertActionRequest(@NotBlank @Size(max = 500) String note) { }
    public record AlertAssignmentRequest(@Min(1) long targetUserId,
            @NotBlank @Size(max = 500) String note) { }

    public record AttestRequest(@NotBlank @Size(min = 64, max = 64) String observedSha256,
                                @Min(1) long observedSizeBytes) { }
}
