package io.duno.server.api;

import io.duno.core.api.ApiResponse;
import io.duno.server.developer.DataModelDraftService;
import io.duno.server.developer.DataModelDraftService.FieldDefinition;
import io.duno.server.developer.DataModelRelationService;
import io.duno.server.developer.ModelReleaseDdlManifestService;
import io.duno.server.developer.ModelRecordQueryService;
import io.duno.server.developer.ModelCleanupTaskService;
import io.duno.server.developer.DataModelRelationService.RelationDefinition;
import io.duno.server.developer.DataModelRelationService.RelationSqlPreview;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@Validated
@RequestMapping("/api/v1/developer/models")
public class DataModelController {
    private final DataModelDraftService models;
    private final DataModelRelationService relations;
    private final ModelReleaseDdlManifestService releaseDdlManifests;
    private final ModelRecordQueryService recordQueries;
    private final ModelCleanupTaskService cleanupTasks;

    public DataModelController(DataModelDraftService models, DataModelRelationService relations,
                               ModelReleaseDdlManifestService releaseDdlManifests,
                               ModelRecordQueryService recordQueries,
                               ModelCleanupTaskService cleanupTasks) {
        this.models = models;
        this.relations = relations;
        this.releaseDdlManifests = releaseDdlManifests;
        this.recordQueries = recordQueries;
        this.cleanupTasks = cleanupTasks;
    }

    @GetMapping
    public ApiResponse<List<DataModelDraftService.ModelSummary>> list(HttpServletRequest request) {
        return ApiResponse.ok(models.list(), traceId(request));
    }

    @GetMapping("/{modelId}")
    public ApiResponse<DataModelDraftService.ModelDetail> get(
            @PathVariable long modelId, HttpServletRequest request) {
        return ApiResponse.ok(models.get(modelId), traceId(request));
    }

    @PostMapping
    public ApiResponse<Long> create(@Valid @RequestBody ModelDraftRequest body, HttpServletRequest request) {
        long id = models.create(body.modelCode(), body.modelName(), body.description(),
                body.fields().stream().map(FieldRequest::toDefinition).toList(),
                toIndexes(body.indexes()));
        return ApiResponse.ok(id, traceId(request));
    }

    @GetMapping("/{modelId}/relations")
    public ApiResponse<List<RelationDefinition>> relations(
            @PathVariable long modelId, HttpServletRequest request) {
        return ApiResponse.ok(relations.list(modelId), traceId(request));
    }

    @PutMapping("/{modelId}/relations")
    public ApiResponse<List<RelationDefinition>> replaceRelations(
            @PathVariable long modelId, @Valid @RequestBody RelationUpdateRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(relations.replace(modelId, body.expectedVersion(), body.relations().stream()
                .map(RelationRequest::toDefinition).toList()), traceId(request));
    }

    @GetMapping("/{modelId}/relations/preview")
    public ApiResponse<RelationSqlPreview> relationPreview(
            @PathVariable long modelId, HttpServletRequest request) {
        return ApiResponse.ok(relations.preview(modelId), traceId(request));
    }

    @GetMapping("/{modelId}/relations/schema-drift")
    public ApiResponse<DataModelRelationService.RelationSchemaDrift> relationSchemaDrift(
            @PathVariable long modelId, HttpServletRequest request) {
        return ApiResponse.ok(relations.schemaDrift(modelId), traceId(request));
    }

    @GetMapping("/{modelId}/schema-drift")
    public ApiResponse<DataModelDraftService.ModelSchemaDrift> schemaDrift(
            @PathVariable long modelId, HttpServletRequest request) {
        return ApiResponse.ok(models.schemaDrift(modelId), traceId(request));
    }

    @GetMapping("/{modelId}/records")
    public ApiResponse<ModelRecordQueryService.RecordPage> records(
            @PathVariable @Min(1) long modelId,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1000000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int pageSize,
            @RequestParam(defaultValue = "") String q,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.list(modelId, page, pageSize, q), traceId(request));
    }

    @GetMapping("/{modelId}/records/deleted")
    public ApiResponse<ModelRecordQueryService.DeletedRecordPage> deletedRecords(
            @PathVariable @Min(1) long modelId,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1000000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int pageSize,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.listDeleted(modelId, page, pageSize), traceId(request));
    }

    @GetMapping("/{modelId}/records/deleted/retention-preview")
    public ApiResponse<ModelRecordQueryService.DeletedRetentionPreview> deletedRetentionPreview(
            @PathVariable @Min(1) long modelId,
            @RequestParam(defaultValue = "90") @Min(30) @Max(3650) int minimumAgeDays,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1000000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int pageSize,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.previewDeletedRetention(
                modelId, minimumAgeDays, page, pageSize), traceId(request));
    }

    @GetMapping("/{modelId}/retention-policy")
    public ApiResponse<ModelRecordQueryService.RetentionPolicyOverview> retentionPolicy(
            @PathVariable @Min(1) long modelId, HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.retentionPolicy(modelId), traceId(request));
    }

    @PostMapping("/{modelId}/retention-policy")
    public ApiResponse<ModelRecordQueryService.RetentionPolicyVersion> proposeRetentionPolicy(
            @PathVariable @Min(1) long modelId, @Valid @RequestBody RetentionPolicyProposalRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.proposeRetentionPolicy(
                modelId, body.minimumAgeDays(), body.reason()), traceId(request));
    }

    @PostMapping("/retention-policy-versions/{policyVersionId}/approve")
    public ApiResponse<ModelRecordQueryService.RetentionPolicyDecision> approveRetentionPolicy(
            @PathVariable @Min(1) long policyVersionId, @Valid @RequestBody MigrationDecisionRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.decideRetentionPolicy(policyVersionId, "APPROVED", body.note() == null ? "" : body.note()),
                traceId(request));
    }

    @PostMapping("/retention-policy-versions/{policyVersionId}/reject")
    public ApiResponse<ModelRecordQueryService.RetentionPolicyDecision> rejectRetentionPolicy(
            @PathVariable @Min(1) long policyVersionId, @Valid @RequestBody MigrationDecisionRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.decideRetentionPolicy(policyVersionId, "REJECTED", body.note() == null ? "" : body.note()),
                traceId(request));
    }

    @GetMapping("/{modelId}/records/deleted/retention-preview/current")
    public ApiResponse<ModelRecordQueryService.DeletedRetentionPreview> deletedRetentionPreviewUsingPolicy(
            @PathVariable @Min(1) long modelId,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1000000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int pageSize,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.previewDeletedRetentionUsingPolicy(modelId, page, pageSize),
                traceId(request));
    }

    @GetMapping("/{modelId}/cleanup-batches")
    public ApiResponse<java.util.List<ModelRecordQueryService.CleanupBatch>> cleanupBatches(
            @PathVariable @Min(1) long modelId, HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.cleanupBatches(modelId), traceId(request));
    }

    @GetMapping("/{modelId}/cleanup-batches/{cleanupBatchId}")
    public ApiResponse<ModelRecordQueryService.CleanupBatch> cleanupBatch(
            @PathVariable @Min(1) long modelId, @PathVariable @Min(1) long cleanupBatchId,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.cleanupBatch(modelId, cleanupBatchId), traceId(request));
    }

    @PostMapping("/{modelId}/cleanup-batches/current")
    public ApiResponse<ModelRecordQueryService.CleanupBatch> createCleanupBatch(
            @PathVariable @Min(1) long modelId, HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.createCleanupBatch(modelId), traceId(request));
    }

    @GetMapping("/{modelId}/cleanup-execution-authorizations")
    public ApiResponse<List<ModelRecordQueryService.CleanupExecutionAuthorizationSummary>> cleanupExecutionAuthorizations(
            @PathVariable @Min(1) long modelId, HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.cleanupExecutionAuthorizations(modelId), traceId(request));
    }

    @PostMapping("/{modelId}/cleanup-batches/{cleanupBatchId}/execution-authorization")
    public ApiResponse<ModelRecordQueryService.CleanupExecutionAuthorization> authorizeCleanupExecution(
            @PathVariable @Min(1) long modelId, @PathVariable @Min(1) long cleanupBatchId,
            @Valid @RequestBody CleanupExecutionAuthorizationRequest body, HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.authorizeCleanupExecution(modelId, cleanupBatchId, body.note()),
                traceId(request));
    }

    @PostMapping("/{modelId}/cleanup-batches/{cleanupBatchId}/preflight")
    public ApiResponse<ModelRecordQueryService.CleanupPreflight> preflightCleanupBatch(
            @PathVariable @Min(1) long modelId, @PathVariable @Min(1) long cleanupBatchId,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.preflightCleanupBatch(modelId, cleanupBatchId), traceId(request));
    }

    @GetMapping("/{modelId}/cleanup-batches/{cleanupBatchId}/preflights")
    public ApiResponse<java.util.List<ModelRecordQueryService.CleanupPreflight>> cleanupPreflights(
            @PathVariable @Min(1) long modelId, @PathVariable @Min(1) long cleanupBatchId,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.cleanupPreflights(modelId, cleanupBatchId), traceId(request));
    }

    @PostMapping("/cleanup-batches/{cleanupBatchId}/approve")
    public ApiResponse<ModelRecordQueryService.CleanupBatchDecision> approveCleanupBatch(
            @PathVariable @Min(1) long cleanupBatchId,
            @Valid @RequestBody MigrationDecisionRequest body, HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.decideCleanupBatch(cleanupBatchId, "APPROVED",
                body.note() == null ? "" : body.note()), traceId(request));
    }

    @PostMapping("/cleanup-batches/{cleanupBatchId}/reject")
    public ApiResponse<ModelRecordQueryService.CleanupBatchDecision> rejectCleanupBatch(
            @PathVariable @Min(1) long cleanupBatchId,
            @Valid @RequestBody MigrationDecisionRequest body, HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.decideCleanupBatch(cleanupBatchId, "REJECTED",
                body.note() == null ? "" : body.note()), traceId(request));
    }

    @GetMapping("/{modelId}/cleanup-tasks")
    public ApiResponse<List<ModelCleanupTaskService.TaskSummary>> cleanupTasks(
            @PathVariable @Min(1) long modelId, HttpServletRequest request) {
        return ApiResponse.ok(cleanupTasks.list(modelId), traceId(request));
    }

    @PostMapping("/{modelId}/cleanup-tasks")
    public ApiResponse<ModelCleanupTaskService.TaskView> createCleanupTask(
            @PathVariable @Min(1) long modelId,
            @Valid @RequestBody CleanupTaskCreateRequest body, HttpServletRequest request) {
        return ApiResponse.ok(cleanupTasks.create(modelId, body.executionAuthorizationId(), body.note()),
                traceId(request));
    }

    @GetMapping("/{modelId}/cleanup-tasks/{taskId}")
    public ApiResponse<ModelCleanupTaskService.TaskView> cleanupTask(
            @PathVariable @Min(1) long modelId, @PathVariable @Min(1) long taskId,
            HttpServletRequest request) {
        return ApiResponse.ok(cleanupTasks.get(modelId, taskId), traceId(request));
    }

    @PostMapping("/{modelId}/cleanup-tasks/{taskId}/events")
    public ApiResponse<ModelCleanupTaskService.TaskView> appendCleanupTaskEvent(
            @PathVariable @Min(1) long modelId, @PathVariable @Min(1) long taskId,
            @Valid @RequestBody CleanupTaskEventRequest body, HttpServletRequest request) {
        return ApiResponse.ok(cleanupTasks.appendEvent(modelId, taskId, body.expectedFromStatus(),
                body.toStatus(), body.note()), traceId(request));
    }

    @GetMapping("/{modelId}/records/{recordId}")
    public ApiResponse<java.util.Map<String, Object>> record(
            @PathVariable @Min(1) long modelId, @PathVariable @Min(1) long recordId,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.get(modelId, recordId), traceId(request));
    }

    @GetMapping("/{modelId}/records/{recordId}/lifecycle-history")
    public ApiResponse<ModelRecordQueryService.RecordLifecycleHistoryPage> recordLifecycleHistory(
            @PathVariable @Min(1) long modelId, @PathVariable @Min(1) long recordId,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1000000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int pageSize,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.lifecycleHistory(modelId, recordId, page, pageSize),
                traceId(request));
    }

    @GetMapping("/{modelId}/records/relations/{relationCode}/options")
    public ApiResponse<ModelRecordQueryService.RelationOptions> relationOptions(
            @PathVariable @Min(1) long modelId, @PathVariable String relationCode,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int pageSize,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.relationOptions(modelId, relationCode, q, page, pageSize),
                traceId(request));
    }

    @GetMapping("/{modelId}/records/{recordId}/relations/{relationCode}")
    public ApiResponse<ModelRecordQueryService.RelationRecord> recordRelation(
            @PathVariable @Min(1) long modelId, @PathVariable @Min(1) long recordId,
            @PathVariable String relationCode, HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.getRelation(modelId, recordId, relationCode), traceId(request));
    }

    @PostMapping("/{modelId}/records")
    public ApiResponse<ModelRecordQueryService.CreatedRecord> createRecord(
            @PathVariable @Min(1) long modelId, @Valid @RequestBody RecordWriteRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.create(modelId, body.values()), traceId(request));
    }

    @PutMapping("/{modelId}/records/{recordId}")
    public ApiResponse<ModelRecordQueryService.UpdatedRecord> updateRecord(
            @PathVariable @Min(1) long modelId, @PathVariable @Min(1) long recordId,
            @Valid @RequestBody RecordUpdateRequest body, HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.update(modelId, recordId,
                body.expectedVersion(), body.values()), traceId(request));
    }

    @DeleteMapping("/{modelId}/records/{recordId}")
    public ApiResponse<ModelRecordQueryService.RecordLifecycleResult> softDeleteRecord(
            @PathVariable @Min(1) long modelId, @PathVariable @Min(1) long recordId,
            @RequestParam @Min(1) long expectedVersion, HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.softDelete(modelId, recordId, expectedVersion), traceId(request));
    }

    @PostMapping("/{modelId}/records/{recordId}/restore")
    public ApiResponse<ModelRecordQueryService.RecordLifecycleResult> restoreRecord(
            @PathVariable @Min(1) long modelId, @PathVariable @Min(1) long recordId,
            @RequestParam @Min(1) long expectedVersion, HttpServletRequest request) {
        return ApiResponse.ok(recordQueries.restore(modelId, recordId, expectedVersion), traceId(request));
    }

    @GetMapping("/{modelId}/releases")
    public ApiResponse<List<DataModelDraftService.ModelRelease>> releases(
            @PathVariable long modelId, HttpServletRequest request) {
        return ApiResponse.ok(models.listReleases(modelId), traceId(request));
    }

    @GetMapping("/{modelId}/releases/{releaseNumber}/crud-contract")
    public ApiResponse<DataModelDraftService.CrudContract> crudContract(
            @PathVariable long modelId, @PathVariable @Min(1) int releaseNumber,
            HttpServletRequest request) {
        return ApiResponse.ok(models.crudContract(modelId, releaseNumber), traceId(request));
    }

    @GetMapping("/{modelId}/releases/{releaseNumber}/openapi")
    public ApiResponse<DataModelDraftService.OpenApiPreview> openApiPreview(
            @PathVariable long modelId, @PathVariable @Min(1) int releaseNumber,
            HttpServletRequest request) {
        return ApiResponse.ok(models.openApiPreview(modelId, releaseNumber), traceId(request));
    }

    @GetMapping("/{modelId}/releases/{releaseNumber}/source-preview")
    public ApiResponse<DataModelDraftService.CrudSourcePreview> crudSourcePreview(
            @PathVariable long modelId, @PathVariable @Min(1) int releaseNumber,
            HttpServletRequest request) {
        return ApiResponse.ok(models.crudSourcePreview(modelId, releaseNumber), traceId(request));
    }

    @PostMapping("/{modelId}/releases")
    public ApiResponse<DataModelDraftService.ModelRelease> publish(
            @PathVariable long modelId, @Valid @RequestBody PublishRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(models.publish(modelId, body.expectedVersion()), traceId(request));
    }

    @GetMapping("/{modelId}/releases/{releaseNumber}/ddl-plan")
    public ApiResponse<ModelReleaseDdlManifestService.ReleaseDdlPlan> releaseDdlPlan(
            @PathVariable long modelId, @PathVariable int releaseNumber, HttpServletRequest request) {
        return ApiResponse.ok(releaseDdlManifests.preview(modelId, releaseNumber), traceId(request));
    }

    @GetMapping("/{modelId}/migration-records")
    public ApiResponse<List<DataModelDraftService.MigrationRecord>> migrationRecords(
            @PathVariable long modelId, HttpServletRequest request) {
        return ApiResponse.ok(models.listMigrationRecords(modelId), traceId(request));
    }

    @PostMapping("/{modelId}/migration-records")
    public ApiResponse<DataModelDraftService.MigrationRecord> recordMigrationPlan(
            @PathVariable long modelId, HttpServletRequest request) {
        return ApiResponse.ok(models.recordMigrationPlan(modelId), traceId(request));
    }

    @GetMapping("/{modelId}/migration-approvals")
    public ApiResponse<List<DataModelDraftService.MigrationApproval>> migrationApprovals(
            @PathVariable long modelId, HttpServletRequest request) {
        return ApiResponse.ok(models.listMigrationApprovals(modelId), traceId(request));
    }

    @PostMapping("/migration-records/{recordId}/tasks")
    public ApiResponse<DataModelDraftService.MigrationTask> prepareMigrationTask(
            @PathVariable long recordId, HttpServletRequest request) {
        return ApiResponse.ok(models.prepareMigrationTask(recordId), traceId(request));
    }

    @PostMapping("/migration-tasks/{taskId}/install-manifest")
    public ApiResponse<ModelReleaseDdlManifestService.InstallManifestBinding> bindMigrationTaskInstallManifest(
            @PathVariable long taskId, HttpServletRequest request) {
        return ApiResponse.ok(releaseDdlManifests.bindToMigrationTask(taskId), traceId(request));
    }

    @GetMapping("/migration-tasks/{taskId}/inspection")
    public ApiResponse<DataModelDraftService.MigrationTaskInspection> inspectMigrationTask(
            @PathVariable long taskId, HttpServletRequest request) {
        return ApiResponse.ok(models.inspectMigrationTask(taskId), traceId(request));
    }

    @GetMapping("/migration-tasks/{taskId}/events")
    public ApiResponse<List<DataModelDraftService.MigrationTaskEvent>> migrationTaskEvents(
            @PathVariable long taskId,
            @RequestParam(defaultValue = "0") long afterId,
            @RequestParam(defaultValue = "100") int limit,
            HttpServletRequest request) {
        return ApiResponse.ok(models.listMigrationTaskEvents(taskId, afterId, limit), traceId(request));
    }

    @PostMapping("/migration-tasks/{taskId}/execution-attempts")
    public ApiResponse<DataModelDraftService.MigrationExecutionAttempt> recordBlockedExecutionAttempt(
            @PathVariable long taskId, @Valid @RequestBody ExecutionAttemptRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(models.recordBlockedMigrationExecutionAttempt(taskId, body.idempotencyKey()),
                traceId(request));
    }

    @GetMapping("/migration-tasks/{taskId}/execution-attempts")
    public ApiResponse<List<DataModelDraftService.MigrationExecutionAttempt>> migrationExecutionAttempts(
            @PathVariable long taskId,
            @RequestParam(defaultValue = "0") long afterId,
            @RequestParam(defaultValue = "100") int limit,
            HttpServletRequest request) {
        return ApiResponse.ok(models.listMigrationExecutionAttempts(taskId, afterId, limit), traceId(request));
    }

    @PostMapping("/migration-tasks/{taskId}/cancel")
    public ApiResponse<DataModelDraftService.MigrationTask> cancelMigrationTask(
            @PathVariable long taskId, HttpServletRequest request) {
        return ApiResponse.ok(models.cancelMigrationTask(taskId), traceId(request));
    }

    @GetMapping("/{modelId}/migration-tasks")
    public ApiResponse<List<DataModelDraftService.MigrationTask>> migrationTasks(
            @PathVariable long modelId, HttpServletRequest request) {
        return ApiResponse.ok(models.listMigrationTasks(modelId), traceId(request));
    }

    @GetMapping("/migration-records/{recordId}/preflight")
    public ApiResponse<DataModelDraftService.MigrationPreflight> migrationPreflight(
            @PathVariable long recordId, HttpServletRequest request) {
        return ApiResponse.ok(models.migrationPreflight(recordId), traceId(request));
    }

    @GetMapping("/migration-records/{recordId}/preflight-evidence")
    public ApiResponse<List<DataModelDraftService.MigrationPreflightHistoryItem>> migrationPreflightHistory(
            @PathVariable long recordId,
            @RequestParam(defaultValue = "0") long afterId,
            @RequestParam(defaultValue = "50") int limit,
            HttpServletRequest request) {
        return ApiResponse.ok(models.listMigrationPreflightHistory(recordId, afterId, limit),
                traceId(request));
    }

    @PostMapping("/migration-records/{recordId}/preflight")
    public ApiResponse<DataModelDraftService.MigrationPreflightEvidence> recordMigrationPreflight(
            @PathVariable long recordId, HttpServletRequest request) {
        return ApiResponse.ok(models.recordMigrationPreflight(recordId), traceId(request));
    }

    @PostMapping("/migration-records/{recordId}/approve")
    public ApiResponse<DataModelDraftService.MigrationApproval> approveMigrationPlan(
            @PathVariable long recordId, @Valid @RequestBody MigrationDecisionRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(models.decideMigrationPlan(recordId, true, body.note()), traceId(request));
    }

    @PostMapping("/migration-records/{recordId}/reject")
    public ApiResponse<DataModelDraftService.MigrationApproval> rejectMigrationPlan(
            @PathVariable long recordId, @Valid @RequestBody MigrationDecisionRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(models.decideMigrationPlan(recordId, false, body.note()), traceId(request));
    }

    @GetMapping("/{modelId}/migration-plan")
    public ApiResponse<DataModelDraftService.ModelMigrationPlan> migrationPlan(
            @PathVariable long modelId, HttpServletRequest request) {
        return ApiResponse.ok(models.migrationPlan(modelId), traceId(request));
    }

    @GetMapping("/{modelId}/preview")
    public ApiResponse<DataModelDraftService.ModelSqlPreview> preview(
            @PathVariable long modelId, HttpServletRequest request) {
        return ApiResponse.ok(models.preview(modelId), traceId(request));
    }

    @PutMapping("/{modelId}")
    public ApiResponse<Boolean> update(@PathVariable long modelId,
            @Valid @RequestBody ModelUpdateRequest body, HttpServletRequest request) {
        return ApiResponse.ok(models.update(modelId, body.expectedVersion(), body.modelName(), body.description(),
                body.fields().stream().map(FieldRequest::toDefinition).toList(),
                body.indexes() == null ? null : toIndexes(body.indexes())),
                traceId(request));
    }

    @DeleteMapping("/{modelId}")
    public ApiResponse<Boolean> archive(@PathVariable long modelId, HttpServletRequest request) {
        return ApiResponse.ok(models.archive(modelId), traceId(request));
    }

    private static List<DataModelDraftService.IndexDefinition> toIndexes(List<IndexRequest> indexes) {
        return indexes == null ? List.of() : indexes.stream().map(IndexRequest::toDefinition).toList();
    }

    private static String traceId(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_ATTRIBUTE);
        return value instanceof String id ? id : "unknown";
    }

    public record RelationUpdateRequest(@Min(1) int expectedVersion,
                                        @NotNull @Size(max = 50)
                                        List<@NotNull @Valid RelationRequest> relations) { }
    public record RelationRequest(
            @NotBlank @Pattern(regexp = "[a-z][a-z0-9_]{0,47}") String relationCode,
            @Min(1) long targetModelId,
            @NotBlank @Pattern(regexp = "[a-z][a-z0-9_]{0,62}") String sourceFieldCode,
            @NotBlank @Pattern(regexp = "[a-z][a-z0-9_]{0,62}") String targetFieldCode,
            @NotBlank @Size(max = 16) String onDelete,
            @NotBlank @Size(max = 16) String onUpdate,
            @Min(0) int sortOrder) {
        RelationDefinition toDefinition() {
            return new RelationDefinition(relationCode, targetModelId, sourceFieldCode,
                    targetFieldCode, onDelete, onUpdate, sortOrder);
        }
    }

    public record RecordWriteRequest(
            @NotNull @Size(min = 1, max = 100) java.util.Map<@NotBlank String, Object> values) { }

    public record RecordUpdateRequest(
            @Min(1) long expectedVersion,
            @NotNull @Size(min = 1, max = 100) java.util.Map<@NotBlank String, Object> values) { }

    public record PublishRequest(@Min(1) int expectedVersion) { }
    public record MigrationDecisionRequest(@Size(max = 1000) String note) { }
    public record RetentionPolicyProposalRequest(
            @Min(30) @Max(3650) int minimumAgeDays,
            @NotBlank @Size(max = 1000) String reason) { }
    public record CleanupExecutionAuthorizationRequest(
            @NotBlank @Size(max = 1000) String note) { }

    public record CleanupTaskCreateRequest(
            @Min(1) long executionAuthorizationId,
            @NotBlank @Size(max = 1000) String note) { }
    public record CleanupTaskEventRequest(
            @NotBlank @Size(max = 24) String expectedFromStatus,
            @NotBlank @Size(max = 24) String toStatus,
            @NotBlank @Size(max = 1000) String note) { }

    public record ExecutionAttemptRequest(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._:-]{7,127}") String idempotencyKey) { }

    public record ModelDraftRequest(
            @NotBlank @Pattern(regexp = "[a-z][a-z0-9_]{1,62}") String modelCode,
            @NotBlank @Size(max = 128) String modelName,
            @Size(max = 512) String description,
            @NotNull @Size(max = 100) List<@NotNull @Valid FieldRequest> fields,
            @Size(max = 50) List<@NotNull @Valid IndexRequest> indexes) { }

    public record ModelUpdateRequest(
            @Min(1) int expectedVersion,
            @NotBlank @Size(max = 128) String modelName,
            @Size(max = 512) String description,
            @NotNull @Size(max = 100) List<@Valid FieldRequest> fields,
            @Size(max = 50) List<@NotNull @Valid IndexRequest> indexes) { }

    public record IndexRequest(
            @NotBlank @Pattern(regexp = "[a-z][a-z0-9_]{0,47}") String indexCode,
            @NotNull @Size(min = 1, max = 8) List<@NotBlank @Pattern(regexp = "[a-z][a-z0-9_]{0,62}") String> fieldCodes,
            boolean uniqueValue,
            @Min(0) int sortOrder) {
        DataModelDraftService.IndexDefinition toDefinition() {
            return new DataModelDraftService.IndexDefinition(indexCode, fieldCodes, uniqueValue, sortOrder);
        }
    }

    public record FieldRequest(
            @NotBlank @Pattern(regexp = "[a-z][a-z0-9_]{0,62}") String fieldCode,
            @NotBlank @Size(max = 128) String fieldName,
            @NotBlank @Size(max = 16) String fieldType,
            boolean required,
            boolean uniqueValue,
            @Min(1) @Max(4000) Integer lengthLimit,
            @Min(0) int sortOrder,
            boolean sensitive) {
        FieldDefinition toDefinition() {
            return new FieldDefinition(fieldCode, fieldName, fieldType, required,
                    uniqueValue, lengthLimit, sortOrder, sensitive);
        }
    }
}
